package lucasslf.battle_service.infra;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lucasslf.battle_service.infra.RecordingStore.RecordingInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Recording retention. A 35-round recording is roughly 42 MB
 * uncompressed, so recordings cannot accumulate forever: keep the
 * recent ones, prune the rest on a schedule.
 *
 * <p>Policy, both knobs configurable and 0 = disabled:
 * {@code battle.recording.retention.keep-days} (default 30)
 * deletes recordings older than that; {@code max-recordings}
 * (default 500) keeps only the newest that many battles'
 * recordings. A recording is deleted when either rule says so.
 * Battle results/standings live in championship-service and are
 * unaffected — only replay data goes.
 *
 * <p>Exception: recordings behind an active ladder Watch link
 * (latest counted battle per pairing, from championship-service's
 * {@code /public-ladders/linked-recordings}) are never pruned
 * while linked — a Watch link to a purged replay is dead UX.
 * Protection is bounded by
 * {@code battle.recording.retention.max-protected-recordings}
 * (default 2000, newest links first; 0 disables protection), and
 * protected recordings do not consume the {@code max-recordings}
 * budget, so total kept stays bounded by the two knobs together.
 * Links whose recording still goes (budget exceeded, manual
 * purge) are hidden by championship-service instead. If the
 * linked set cannot be fetched, the regular prune is skipped
 * rather than risk purging a linked recording; the next
 * scheduled run retries. Quarantined recordings are never linked
 * and always prune under their own policy.
 *
 * <p>Runs against the active {@link RecordingStore} (slice 6):
 * object/filesystem recordings list by last-modified, and the
 * composite store also ages out legacy Mongo recordings under the
 * same policy. Quarantined recordings get their own, longer
 * policy (#162): they were never pruned, so a robot forcing
 * invalid recordings grew quarantine storage unbounded.
 */
@Component
@lucasslf.battle_service.ApiRole
public class RecordingRetentionService {

    private static final Logger log =
            LoggerFactory.getLogger(RecordingRetentionService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RecordingStore recordingStore;
    private final long keepDays;
    private final long maxRecordings;
    private final long quarantineKeepDays;
    private final long quarantineMaxRecordings;
    private final long maxProtectedRecordings;
    /** Linked (Watch) battle ids, newest first. Throws on failure
     * so the caller can fail closed instead of pruning blind. */
    private final Supplier<List<String>> linkedBattleIds;

    @Autowired
    public RecordingRetentionService(
            RecordingStore recordingStore,
            @Value("${battle.recording.retention.keep-days:30}")
            long keepDays,
            @Value("${battle.recording.retention.max-recordings:500}")
            long maxRecordings,
            @Value("${battle.recording.retention.quarantine-keep-days:90}")
            long quarantineKeepDays,
            @Value("${battle.recording.retention.quarantine-max-recordings:100}")
            long quarantineMaxRecordings,
            @Value("${battle.recording.retention.max-protected-recordings:2000}")
            long maxProtectedRecordings,
            @Value("${battle.recording.retention.championship-url:"
                    + "http://championship-service:8081}")
            String championshipUrl) {
        this(recordingStore, keepDays, maxRecordings,
                quarantineKeepDays, quarantineMaxRecordings,
                maxProtectedRecordings,
                () -> fetchLinkedBattleIds(
                        championshipUrl, maxProtectedRecordings));
    }

    RecordingRetentionService(RecordingStore recordingStore,
                              long keepDays, long maxRecordings) {
        this(recordingStore, keepDays, maxRecordings, 90, 100,
                0, List::of);
    }

    RecordingRetentionService(RecordingStore recordingStore,
                              long keepDays, long maxRecordings,
                              long quarantineKeepDays,
                              long quarantineMaxRecordings) {
        this(recordingStore, keepDays, maxRecordings,
                quarantineKeepDays, quarantineMaxRecordings,
                0, List::of);
    }

    RecordingRetentionService(RecordingStore recordingStore,
                              long keepDays, long maxRecordings,
                              long quarantineKeepDays,
                              long quarantineMaxRecordings,
                              long maxProtectedRecordings,
                              Supplier<List<String>> linkedBattleIds) {
        this.recordingStore = recordingStore;
        this.keepDays = keepDays;
        this.maxRecordings = maxRecordings;
        this.quarantineKeepDays = quarantineKeepDays;
        this.quarantineMaxRecordings = quarantineMaxRecordings;
        this.maxProtectedRecordings = maxProtectedRecordings;
        this.linkedBattleIds = linkedBattleIds;
    }

    @Scheduled(
            initialDelayString =
                    "${battle.recording.retention.initial-delay-ms:60000}",
            fixedDelayString =
                    "${battle.recording.retention.prune-interval-ms:3600000}")
    public void pruneScheduled() {
        try {
            prune();
        } catch (Exception e) {
            // Retention must never take the service down; the next
            // scheduled run retries.
            log.warn("Recording retention prune failed", e);
        }
    }

    /** Delete recordings outside the retention policy. Returns how
     * many battles' recordings were deleted. */
    public int prune() {
        int deleted = pruneKind(false);
        pruneKind(true);
        return deleted;
    }

    private int pruneKind(boolean quarantine) {
        long kindKeepDays = quarantine ? quarantineKeepDays : keepDays;
        long kindMax = quarantine
                ? quarantineMaxRecordings : maxRecordings;
        if (kindKeepDays <= 0 && kindMax <= 0) {
            return 0;
        }
        Set<String> protectedIds = Set.of();
        if (!quarantine && maxProtectedRecordings > 0) {
            try {
                protectedIds = boundedProtectedIds(
                        linkedBattleIds.get(), maxProtectedRecordings);
            } catch (Exception e) {
                // Fail closed: without the linked set we cannot
                // tell a Watch-linked recording from a prunable
                // one, and purging a linked replay is the bug
                // this protects against. Quarantine still prunes.
                log.warn("Recording retention: linked-recording "
                        + "lookup failed; skipping regular prune", e);
                return 0;
            }
        }
        List<RecordingInfo> recordings = quarantine
                ? recordingStore.listQuarantine()
                : recordingStore.list();
        List<String> expired = selectExpired(
                recordings, Instant.now(), kindKeepDays, kindMax,
                protectedIds);
        int deleted = 0;
        for (String battleId : expired) {
            try {
                if (quarantine) {
                    recordingStore.deleteQuarantine(
                            UUID.fromString(battleId));
                } else {
                    recordingStore.delete(UUID.fromString(battleId));
                }
                deleted++;
            } catch (Exception e) {
                // One bad delete must not block the rest; the next
                // scheduled run retries it.
                log.warn("Recording retention: failed to delete {} {}",
                        quarantine ? "quarantined recording" : "recording",
                        battleId, e);
            }
        }
        if (deleted > 0) {
            log.info("Recording retention: deleted {} {} recordings, "
                            + "{} remain ({} protected)",
                    deleted, quarantine ? "quarantined" : "regular",
                    recordings.size() - deleted, protectedIds.size());
        }
        return deleted;
    }

    /**
     * Which recordings to delete, given oldest-first input:
     * anything older than keepDays, plus everything beyond the
     * newest maxRecordings. Either knob at 0 disables that rule.
     * Protected (ladder-linked) recordings are never selected and
     * do not consume the maxRecordings budget, so the count cap
     * still bounds unprotected storage on its own.
     */
    static List<String> selectExpired(List<RecordingInfo> oldestFirst,
                                      Instant now,
                                      long keepDays,
                                      long maxRecordings,
                                      Set<String> protectedIds) {
        Instant cutoff = keepDays > 0
                ? now.minus(Duration.ofDays(keepDays)) : null;
        long unprotected = oldestFirst.stream()
                .filter(r -> !protectedIds.contains(r.battleId()))
                .count();
        long excess = maxRecordings > 0
                ? Math.max(0, unprotected - maxRecordings) : 0;
        List<String> expired = new ArrayList<>();
        long beyondCapSeen = 0;
        for (RecordingInfo recording : oldestFirst) {
            if (protectedIds.contains(recording.battleId())) {
                continue;
            }
            boolean tooOld = cutoff != null
                    && recording.lastModified().isBefore(cutoff);
            boolean beyondCap = beyondCapSeen < excess;
            beyondCapSeen++;
            if (tooOld || beyondCap) {
                expired.add(recording.battleId());
            }
        }
        return expired;
    }

    static List<String> selectExpired(List<RecordingInfo> oldestFirst,
                                      Instant now,
                                      long keepDays,
                                      long maxRecordings) {
        return selectExpired(oldestFirst, now, keepDays,
                maxRecordings, Set.of());
    }

    /** Newest-first linked ids, deduped and capped at the
     * protection budget. Malformed ids are dropped, never
     * trusted into a delete/keep decision beyond exact match. */
    static Set<String> boundedProtectedIds(List<String> linkedNewestFirst,
                                    long maxProtectedRecordings) {
        Set<String> protectedIds = new LinkedHashSet<>();
        if (linkedNewestFirst == null) {
            throw new IllegalStateException(
                    "linked-recording lookup returned no result");
        }
        for (String battleId : linkedNewestFirst) {
            if (protectedIds.size() >= maxProtectedRecordings) {
                break;
            }
            try {
                protectedIds.add(
                        UUID.fromString(battleId).toString());
            } catch (IllegalArgumentException | NullPointerException e) {
                log.warn("Recording retention: ignoring malformed "
                        + "linked battle id {}", battleId);
            }
        }
        return protectedIds;
    }

    /**
     * GET championship-service's linked-recording ids. The origin
     * is operator-configured (internal network, like
     * ROBOT_SERVICE_ORIGIN); redirects are not followed and the
     * body is size-bounded so a wedged peer cannot stream
     * unbounded bytes into the API role.
     */
    static List<String> fetchLinkedBattleIds(String championshipUrl,
                                             long maxProtectedRecordings) {
        try {
            URI origin = URI.create(championshipUrl.trim());
            if (!("http".equals(origin.getScheme())
                    || "https".equals(origin.getScheme()))
                    || origin.getHost() == null
                    || origin.getUserInfo() != null
                    || origin.getQuery() != null
                    || origin.getFragment() != null
                    || !(origin.getPath() == null
                            || origin.getPath().isEmpty()
                            || "/".equals(origin.getPath()))) {
                throw new IllegalArgumentException(
                        "championship-url must be a bare http(s) origin");
            }
            long limit = Math.max(1, Math.min(maxProtectedRecordings,
                    10000));
            URI uri = origin.resolve(
                    "/public-ladders/linked-recordings?limit=" + limit);
            HttpURLConnection connection =
                    (HttpURLConnection) uri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(10000);
            connection.setRequestProperty("Accept", "application/json");
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException(
                        "championship-service returned HTTP " + status);
            }
            // ~40 bytes per id in JSON; bound generously above the
            // requested limit, never unbounded.
            long maxBytes = 65536 + limit * 64;
            byte[] body;
            try (InputStream in = connection.getInputStream()) {
                body = in.readNBytes((int) Math.min(
                        maxBytes + 1, Integer.MAX_VALUE));
            }
            if (body.length > maxBytes) {
                throw new IOException(
                        "linked-recordings response too large");
            }
            JsonNode battleIds = MAPPER.readTree(body).path("battle_ids");
            if (!battleIds.isArray()) {
                throw new IOException(
                        "linked-recordings response has no battle_ids");
            }
            List<String> ids = new ArrayList<>();
            for (JsonNode battleId : battleIds) {
                if (!battleId.isTextual()) {
                    throw new IOException(
                            "linked-recordings battle id is not a string");
                }
                ids.add(battleId.asText());
            }
            return ids;
        } catch (IOException e) {
            throw new IllegalStateException(
                    "linked-recording lookup failed", e);
        }
    }
}
