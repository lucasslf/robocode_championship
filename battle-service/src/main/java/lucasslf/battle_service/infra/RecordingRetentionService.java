package lucasslf.battle_service.infra;

import lucasslf.battle_service.infra.RecordingStore.RecordingInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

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

    private final RecordingStore recordingStore;
    private final long keepDays;
    private final long maxRecordings;
    private final long quarantineKeepDays;
    private final long quarantineMaxRecordings;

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
            long quarantineMaxRecordings) {
        this.recordingStore = recordingStore;
        this.keepDays = keepDays;
        this.maxRecordings = maxRecordings;
        this.quarantineKeepDays = quarantineKeepDays;
        this.quarantineMaxRecordings = quarantineMaxRecordings;
    }

    RecordingRetentionService(RecordingStore recordingStore,
                              long keepDays, long maxRecordings) {
        this(recordingStore, keepDays, maxRecordings, 90, 100);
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
        List<RecordingInfo> recordings = quarantine
                ? recordingStore.listQuarantine()
                : recordingStore.list();
        List<String> expired = selectExpired(
                recordings, Instant.now(), kindKeepDays, kindMax);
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
                            + "{} remain",
                    deleted, quarantine ? "quarantined" : "regular",
                    recordings.size() - deleted);
        }
        return deleted;
    }

    /**
     * Which recordings to delete, given oldest-first input:
     * anything older than keepDays, plus everything beyond the
     * newest maxRecordings. Either knob at 0 disables that rule.
     */
    static List<String> selectExpired(List<RecordingInfo> oldestFirst,
                                      Instant now,
                                      long keepDays,
                                      long maxRecordings) {
        Instant cutoff = keepDays > 0
                ? now.minus(Duration.ofDays(keepDays)) : null;
        int excess = maxRecordings > 0
                ? (int) Math.max(0, oldestFirst.size() - maxRecordings) : 0;
        List<String> expired = new ArrayList<>();
        for (int i = 0; i < oldestFirst.size(); i++) {
            RecordingInfo recording = oldestFirst.get(i);
            boolean tooOld = cutoff != null
                    && recording.lastModified().isBefore(cutoff);
            boolean beyondCap = i < excess;
            if (tooOld || beyondCap) {
                expired.add(recording.battleId());
            }
        }
        return expired;
    }
}
