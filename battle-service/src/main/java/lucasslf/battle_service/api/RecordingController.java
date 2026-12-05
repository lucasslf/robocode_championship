package lucasslf.battle_service.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lucasslf.battle_service.infra.MongoRecordingStore;
import lucasslf.battle_service.infra.RecordingStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.stream.Stream;

/**
 * Replay data for the web visualizer (app slice 10).
 *
 * <p>Recordings are gzipped JSONL in object storage (slice 6;
 * legacy ones still in Mongo), and a full battle is tens of MB
 * uncompressed, so this endpoint streams the recording line by
 * line and returns one round at a time, downsampled by
 * {@code stride} turns. Only battle_started / round_started /
 * requested-round turn/timeline/capture lines are JSON-parsed; scan and
 * other rounds are skipped by their fixed-order type prefix. The web server calls
 * it only after championship-service has authorized the battle
 * result for the viewer (private ladders stay private);
 * battle-service itself is not published outside the compose
 * network.
 *
 * <p>Capture data (console/paint/debug properties/stack traces,
 * issue #153) is robot-owner-only: it reveals a bot's internal
 * model, so it is included only for the participant indices the
 * web tier lists in {@code capture} (comma-separated, e.g.
 * {@code capture=0}), which it derives from the viewer's identity
 * via championship-service. The default is no capture at all —
 * a caller that does not assert ownership gets none, and
 * {@code robot_error} timeline markers for other robots have
 * their error/stackTrace stripped.
 */
@RestController
@lucasslf.battle_service.ApiRole
public class RecordingController {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // Guest-DoS bounds (security review #6): a replay parses a
    // ~42 MB recording, so cap the round parameter, cache built
    // replays in-process (recordings are immutable once stored),
    // and bound how many uncached replays build concurrently.
    // Excess requests get 429 instead of queueing unboundedly
    // behind the single API-role instance. Cache hits bypass the
    // semaphore. Sizes are env-tunable; 0 disables the cache.
    static final int MAX_ROUND = 200;
    private final int cacheMaxEntries;
    // Byte bound as well as entry bound (#162): 32 replay bodies
    // of several MB each pressured the API role's 1g heap. Body
    // length approximates bytes (JSON is near-ASCII). TTL matches
    // the Cache-Control max-age so a pruned/replaced recording is
    // not served forever.
    private final long cacheMaxBytes;
    private final long cacheTtlMillis = envInt(
            "RECORDING_CACHE_TTL_SECONDS", 300) * 1000L;
    private final Semaphore buildPermits = new Semaphore(
            Math.max(1, envInt("RECORDING_MAX_CONCURRENT", 4)));
    private record CachedReplay(String body, String etag,
                                long expiresAtMillis) {
    }
    private final Map<String, CachedReplay> cache =
            new LinkedHashMap<>(16, 0.75f, true);
    private long cacheBytes;
    // Striped locks coalesce concurrent builds of the same replay
    // instead of 429-ing the duplicates (F12).
    private final Object[] buildLocks = new Object[64];
    {
        for (int i = 0; i < buildLocks.length; i++) {
            buildLocks[i] = new Object();
        }
    }

    RecordingController(int cacheMaxEntries, long cacheMaxBytes) {
        this(null, cacheMaxEntries, cacheMaxBytes);
    }

    private RecordingController(RecordingStore recordingStore,
                                int cacheMaxEntries,
                                long cacheMaxBytes) {
        this.recordingStore = recordingStore;
        this.cacheMaxEntries = cacheMaxEntries;
        this.cacheMaxBytes = cacheMaxBytes;
    }

    private CachedReplay cachedReplay(String key) {
        synchronized (cache) {
            CachedReplay hit = cacheMaxEntries > 0
                    && cacheMaxBytes > 0 ? cache.get(key) : null;
            if (hit != null
                    && hit.expiresAtMillis() <= System.currentTimeMillis()) {
                cache.remove(key);
                cacheBytes -= hit.body().length();
                return null;
            }
            return hit;
        }
    }

    /** Test-facing body view of the cache (#162). */
    String cacheGet(String key) {
        CachedReplay hit = cachedReplay(key);
        return hit == null ? null : hit.body();
    }

    /** Test-facing put (#162); production builds use CachedReplay. */
    void cachePut(String key, String body) {
        cachePut(key, new CachedReplay(body, etagOf(body),
                System.currentTimeMillis() + cacheTtlMillis));
    }

    private void cachePut(String key, CachedReplay value) {
        if (cacheMaxEntries <= 0 || cacheMaxBytes <= 0
                || value.body().length() > cacheMaxBytes) {
            return;
        }
        synchronized (cache) {
            CachedReplay previous = cache.put(key, value);
            cacheBytes += value.body().length()
                    - (previous == null ? 0 : previous.body().length());
            var iterator = cache.entrySet().iterator();
            while ((cache.size() > cacheMaxEntries
                    || cacheBytes > cacheMaxBytes)
                    && iterator.hasNext()) {
                Map.Entry<String, CachedReplay> eldest =
                        iterator.next();
                if (eldest.getKey().equals(key)
                        && cache.size() == 1) {
                    break;
                }
                cacheBytes -= eldest.getValue().body().length();
                iterator.remove();
            }
        }
    }

    long cacheBytes() {
        synchronized (cache) {
            return cacheBytes;
        }
    }

    private static String etagOf(String body) {
        try {
            byte[] digest = java.security.MessageDigest
                    .getInstance("SHA-256").digest(body.getBytes(
                            java.nio.charset.StandardCharsets.UTF_8));
            return "\"" + java.util.HexFormat.of()
                    .formatHex(digest) + "\"";
        } catch (java.security.NoSuchAlgorithmException e) {
            return "\"replay\"";
        }
    }

    private final RecordingStore recordingStore;

    @Autowired
    public RecordingController(RecordingStore recordingStore) {
        this(recordingStore,
                envInt("RECORDING_CACHE_MAX_ENTRIES", 32),
                envLong("RECORDING_CACHE_MAX_BYTES",
                        64L * 1024 * 1024));
    }

    /** Cap on one existence check: a robot-details page links at
     * most one battle per opponent, far below this. */
    static final int MAX_EXISTS_IDS = 256;

    /**
     * Which of these battles still have a recording.
     * Championship-service uses it to hide ladder Watch links
     * whose recording retention has purged (protection budget
     * exceeded or manual purge) instead of serving a dead link.
     * Internal-network only, like the recording endpoint; it
     * reveals existence, never replay data.
     */
    @PostMapping(value = "/battles/recordings/exists",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> recordingsExist(
            @RequestBody JsonNode request) {
        JsonNode battleIds = request == null
                ? null : request.path("battle_ids");
        if (battleIds == null || !battleIds.isArray()
                || battleIds.size() > MAX_EXISTS_IDS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "battle_ids must be an array of at most "
                            + MAX_EXISTS_IDS + " ids");
        }
        ArrayNode existing = MAPPER.createArrayNode();
        java.util.Set<UUID> seen = new java.util.LinkedHashSet<>();
        for (JsonNode battleId : battleIds) {
            UUID id;
            try {
                id = UUID.fromString(battleId.asText());
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "battle_ids must be UUIDs");
            }
            if (seen.add(id) && recordingStore.exists(id)) {
                existing.add(id.toString());
            }
        }
        ObjectNode body = MAPPER.createObjectNode();
        body.set("existing_battle_ids", existing);
        return ResponseEntity.ok(body.toString());
    }

    @GetMapping(value = "/battles/{battleId}/recording",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> recording(
            @PathVariable UUID battleId,
            @RequestParam(defaultValue = "1") int round,
            @RequestParam(defaultValue = "2") int stride,
            @RequestParam(defaultValue = "") String capture,
            @RequestHeader(value = "If-None-Match", required = false)
            String ifNoneMatch) {
        if (round < 1 || round > MAX_ROUND) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "round must be between 1 and " + MAX_ROUND);
        }
        if (stride < 1 || stride > 10) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "stride must be between 1 and 10");
        }
        java.util.Set<Integer> captureParticipants =
                parseCapture(capture);
        // Capture rights are part of the payload identity: an
        // owner's replay must never be served to a non-owner from
        // cache, or vice versa.
        String cacheKey = battleId + "/" + round + "/" + stride
                + "/" + new java.util.TreeSet<>(captureParticipants);
        CachedReplay cached = cachedReplay(cacheKey);
        if (cached == null) {
            Object lock = buildLocks[Math.floorMod(
                    cacheKey.hashCode(), buildLocks.length)];
            synchronized (lock) {
                cached = cachedReplay(cacheKey);
                if (cached == null) {
                    cached = buildAndCache(battleId, round, stride,
                            captureParticipants, cacheKey);
                }
            }
        }
        // Private: battle-service is internal and the web tier
        // authorizes each viewer (private ladders stay private);
        // the header only lets that tier reuse a replay briefly.
        CacheControl cacheControl = CacheControl
                .maxAge(Duration.ofMinutes(5)).cachePrivate();
        if (cached.etag().equals(ifNoneMatch)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .cacheControl(cacheControl)
                    .eTag(cached.etag())
                    .build();
        }
        return ResponseEntity.ok()
                .cacheControl(cacheControl)
                .eTag(cached.etag())
                .body(cached.body());
    }

    /** Test-friendly overload without conditional-request header. */
    ResponseEntity<String> recording(
            UUID battleId, int round, int stride, String capture) {
        return recording(battleId, round, stride, capture, null);
    }

    private CachedReplay buildAndCache(
            UUID battleId, int round, int stride,
            java.util.Set<Integer> captureParticipants,
            String cacheKey) {
        if (!buildPermits.tryAcquire()) {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "too many replay requests, retry shortly");
        }
        String body;
        try {
            JsonNode replay;
            try (Stream<String> events =
                    recordingStore.readLines(battleId)) {
                replay = buildReplay(battleId.toString(), events,
                        round, stride, captureParticipants);
            }
            if (replay == null) {
                throw new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "recording or round not found");
            }
            // Return the Jackson 2 tree as raw JSON: Boot 4's
            // web layer serializes with Jackson 3, which does
            // not understand Jackson 2 JsonNode internals.
            body = replay.toString();
        } finally {
            buildPermits.release();
        }
        CachedReplay built = new CachedReplay(body, etagOf(body),
                System.currentTimeMillis() + cacheTtlMillis);
        cachePut(cacheKey, built);
        return built;
    }

    /** Participant indices allowed capture data, from the
     * {@code capture} query parameter ("0", "1", "0,1", or empty
     * for none). Anything else is a caller bug: 400, never a
     * silently wider grant. */
    static java.util.Set<Integer> parseCapture(String capture) {
        java.util.Set<Integer> allowed = new java.util.HashSet<>();
        if (capture == null || capture.isBlank()) {
            return allowed;
        }
        for (String part : capture.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.equals("0") && !trimmed.equals("1")) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "capture must list participant indices 0/1");
            }
            allowed.add(Integer.parseInt(trimmed));
        }
        return allowed;
    }

    static JsonNode buildReplay(
            String battleId, List<String> events, int round, int stride) {
        return buildReplay(battleId, events.stream(), round, stride,
                java.util.Set.of());
    }

    static JsonNode buildReplay(
            String battleId, List<String> events, int round, int stride,
            java.util.Set<Integer> captureParticipants) {
        return buildReplay(battleId, events.stream(), round, stride,
                captureParticipants);
    }

    static JsonNode buildReplay(
            String battleId, Stream<String> events, int round,
            int stride) {
        return buildReplay(battleId, events, round, stride,
                java.util.Set.of());
    }

    /**
     * Build the visualizer payload from a stream of recording event
     * JSON lines: battle metadata plus the requested round's turn
     * frames, keeping every {@code stride}-th turn (and always the
     * round's last). Returns null when there is no battle_started
     * event. Consumes the stream; the caller closes it.
     */
    // Timeline events the replay UI surfaces as markers. Scan
    // events are excluded: they are ~26% of recording bytes and
    // the scan arc is drawn from prevRadarHeading instead.
    private static final Set<String> TIMELINE_TYPES = Set.of(
            "shot", "bullet_hit", "bullet_hit_bullet",
            "bullet_missed", "robot_hit", "wall_hit", "death",
            "skipped_turn", "robot_error", "round_ended",
            "match_killed");
    // Bound the timeline payload even for a pathological round.
    private static final int MAX_TIMELINE_EVENTS = 10_000;
    // Bound the capture payload the same way (issue #152): engine
    // budgets bound new recordings, but legacy/duplicated ones
    // must not produce an unbounded replay. Excess is dropped and
    // flagged via captureTruncated in the payload.
    static final int MAX_CAPTURE_EVENTS = 10_000;

    /**
     * Build the visualizer payload from a stream of recording event
     * JSON lines: battle metadata, the requested round's turn
     * frames (every {@code stride}-th turn, always the last), the
     * round's non-scan timeline events, and its capture events.
     * Returns null when
     * there is no battle_started event or the requested round was
     * never started. Consumes the stream; the caller closes it.
     */
    // Timeline types that must survive the cap (F8): in a spammy
    // round the death/error/round-end at the tail are exactly what
    // a first-N cap dropped.
    private static final Set<String> IMPORTANT_TIMELINE_TYPES = Set.of(
            "death", "robot_error", "round_ended", "match_killed");

    private record TimedNode(long seq, JsonNode node) {
    }

    /** Bounded timeline with important-event priority (F8). */
    private static final class Timeline {
        private final Map<String, TimedNode> important =
                new LinkedHashMap<>();
        private final Map<String, TimedNode> ordinary =
                new LinkedHashMap<>();
        private long seq;
        boolean truncated;

        void add(JsonNode node) {
            String key = node.toString();
            if (important.containsKey(key)
                    || ordinary.containsKey(key)) {
                return; // duplicate recording dedupe
            }
            boolean isImportant = IMPORTANT_TIMELINE_TYPES.contains(
                    node.path("type").asText(""));
            if (isImportant) {
                while (important.size() + ordinary.size()
                        >= MAX_TIMELINE_EVENTS
                        && !ordinary.isEmpty()) {
                    String eldest = ordinary.keySet().iterator().next();
                    ordinary.remove(eldest);
                    truncated = true;
                }
                if (important.size() + ordinary.size()
                        >= MAX_TIMELINE_EVENTS) {
                    truncated = true;
                    return;
                }
                important.put(key, new TimedNode(seq++, node));
            } else {
                if (important.size() + ordinary.size()
                        >= MAX_TIMELINE_EVENTS) {
                    truncated = true;
                    return;
                }
                ordinary.put(key, new TimedNode(seq++, node));
            }
        }

        ArrayNode toArray() {
            java.util.List<TimedNode> all =
                    new java.util.ArrayList<>(ordinary.values());
            all.addAll(important.values());
            all.sort(java.util.Comparator
                    .comparingLong((TimedNode t) ->
                            t.node().path("turn").asLong(0))
                    .thenComparingLong(TimedNode::seq));
            ArrayNode array = MAPPER.createArrayNode();
            all.forEach(t -> array.add(t.node()));
            return array;
        }
    }

    /** round_ended records `turns`, not `turn` (F8); normalize so
     * markers/seek land at the round end, old recordings included. */
    private static JsonNode normalizeTimelineNode(JsonNode node) {
        if ("round_ended".equals(node.path("type").asText(""))
                && node.isObject()
                && !node.has("turn")
                && node.has("turns")) {
            ObjectNode copy = ((ObjectNode) node).deepCopy();
            copy.put("turn", node.path("turns").asLong(0));
            return copy;
        }
        return node;
    }

    static JsonNode buildReplay(
            String battleId, Stream<String> events, int round, int stride,
            java.util.Set<Integer> captureParticipants) {
        ObjectNode[] started = {null};
        int[] rounds = {0};
        // Participant identities in battle order (robot_1, robot_2);
        // capture rights are asserted per index (issue #153).
        java.util.List<String> participants =
                new java.util.ArrayList<>();
        boolean[] captureTruncated = {false};
        boolean[] battleEndedSeen = {false};
        JsonNode[] battleResults = {null};
        // Only stride-selected frames are retained (plus the last),
        // not every frame of the round (F12). First frame per turn
        // wins: a duplicated recording interleaving two timelines
        // must not flicker. Timeline/capture dedupe on full content
        // for the same reason.
        TreeMap<Integer, JsonNode> selectedFrames = new TreeMap<>();
        JsonNode[] lastFrame = {null};
        int[] lastFrameTurn = {-1};
        Timeline timeline = new Timeline();
        Map<String, JsonNode> captureEvents = new LinkedHashMap<>();
        // Issue #98: recordings are round-ordered and tens of MB;
        // once a later round starts, nothing for the requested
        // round follows, so stop reading instead of gunzipping the
        // whole battle per replay. Only when battle_started's
        // config carries the total rounds (the round picker needs
        // it); legacy recordings without it scan fully as before.
        java.util.Iterator<String> iterator = events.iterator();
        while (iterator.hasNext()) {
            String event = iterator.next();
            // Prefix filter before JSON parsing: most lines are
            // scans/other rounds the visualizer drops.
            String type = MongoRecordingStore.eventType(event);
            Integer eventRound = MongoRecordingStore.eventRound(event);
            boolean capture = "console".equals(type)
                    || "paint".equals(type)
                    || "robot_error".equals(type)
                    || "debug_properties".equals(type);
            boolean wanted = "battle_started".equals(type)
                    || "round_started".equals(type)
                    || "battle_ended".equals(type)
                    || (eventRound != null && eventRound == round
                            && ("turn".equals(type)
                                    || TIMELINE_TYPES.contains(type)
                                    || capture));
            if (!wanted) {
                continue;
            }
            JsonNode node;
            try {
                node = MAPPER.readTree(event);
            } catch (JsonProcessingException e) {
                continue; // corrupt line: skip, never fail the replay
            }
            switch (type) {
                case "battle_started" -> {
                    // A non-object battle_started is corrupt: skip
                    // it instead of ClassCast-ing (F12).
                    if (started[0] == null && node.isObject()) {
                        started[0] = (ObjectNode) node;
                        for (JsonNode name
                                : node.path("participants")) {
                            participants.add(name.asText());
                        }
                    }
                }
                case "round_started" -> rounds[0] = Math.max(
                        rounds[0], node.path("round").asInt(0));
                case "battle_ended" -> {
                    battleEndedSeen[0] = true;
                    if (node.path("results").isArray()) {
                        battleResults[0] = node.path("results");
                    }
                }
                case "turn" -> {
                    rounds[0] = Math.max(rounds[0], round);
                    int turn = node.path("turn").asInt(0);
                    if (turn % stride == 0) {
                        selectedFrames.putIfAbsent(turn, node);
                    }
                    if (turn > lastFrameTurn[0]) {
                        lastFrameTurn[0] = turn;
                        lastFrame[0] = node;
                    }
                }
                case "console", "paint", "debug_properties" ->
                        addCapture(captureEvents, node, participants,
                                captureParticipants, captureTruncated);
                case "robot_error" -> {
                    // Both a capture event (console panel, owner
                    // only) and a timeline event (marker/list for
                    // everyone, error/stackTrace owner-only).
                    addCapture(captureEvents, node, participants,
                            captureParticipants, captureTruncated);
                    timeline.add(captureAllowed(node,
                            participants, captureParticipants)
                            ? node : stripErrorDetails(node));
                }
                default -> timeline.add(normalizeTimelineNode(node));
            }
            if ("round_started".equals(type)
                    && node.path("round").asInt(0) > round
                    && started[0] != null
                    && started[0].path("config").path("rounds")
                            .asInt(0) > 0) {
                break;
            }
        }
        if (started[0] == null || round > rounds[0]) {
            return null;
        }
        ArrayNode frames = MAPPER.createArrayNode();
        selectedFrames.values().forEach(frames::add);
        if (lastFrame[0] != null
                && !selectedFrames.containsKey(lastFrameTurn[0])) {
            frames.add(lastFrame[0]);
        }
        ObjectNode replay = MAPPER.createObjectNode();
        replay.put("battle_id", battleId);
        replay.set("config", started[0].path("config"));
        replay.set("participants", started[0].path("participants"));
        replay.set("participantDetails",
                participantDetails(started[0]));
        replay.put("round", round);
        // Actual rounds once battle_ended proves the battle is
        // over (a match-killed battle must not offer rounds that
        // never started, F11); before that, the configured total
        // is the best available for the round picker.
        int configRounds = started[0].path("config").path("rounds")
                .asInt(0);
        replay.put("rounds", battleEndedSeen[0]
                ? Math.max(rounds[0], round)
                : Math.max(Math.max(rounds[0], round), configRounds));
        replay.put("stride", stride);
        replay.set("frames", frames);
        replay.set("timelineEvents", timeline.toArray());
        replay.put("timelineTruncated", timeline.truncated);
        if (battleResults[0] != null) {
            replay.set("battleResults", battleResults[0]);
        }
        replay.put("schemaVersion",
                started[0].path("schemaVersion").asInt(1));
        ArrayNode capture = MAPPER.createArrayNode();
        captureEvents.values().forEach(capture::add);
        replay.set("events", capture);
        replay.put("captureTruncated", captureTruncated[0]);
        return replay;
    }

    /** True when the web tier asserted capture rights for the
     * robot this event belongs to. Unknown robots and a missing
     * battle_started fail closed. */
    private static boolean captureAllowed(
            JsonNode node, java.util.List<String> participants,
            java.util.Set<Integer> captureParticipants) {
        int index = participants.indexOf(
                node.path("robot").asText(null));
        return index >= 0 && captureParticipants.contains(index);
    }

    private static void addCapture(
            Map<String, JsonNode> captureEvents, JsonNode node,
            java.util.List<String> participants,
            java.util.Set<Integer> captureParticipants,
            boolean[] captureTruncated) {
        if (!captureAllowed(node, participants, captureParticipants)) {
            return;
        }
        String key = node.toString();
        if (captureEvents.containsKey(key)) {
            return;
        }
        if (captureEvents.size() >= MAX_CAPTURE_EVENTS) {
            captureTruncated[0] = true;
            return;
        }
        captureEvents.put(key, node);
    }

    /** robot_error without the owner-only error/stackTrace. */
    private static JsonNode stripErrorDetails(JsonNode node) {
        if (!node.isObject()) {
            return node;
        }
        ObjectNode stripped = ((ObjectNode) node).deepCopy();
        stripped.remove("error");
        stripped.remove("stackTrace");
        return stripped;
    }

    /**
     * Participant name/version/displayName objects. Recordings
     * from before versions were captured only have the name list;
     * synthesize details with a null version for those.
     */
    private static ArrayNode participantDetails(ObjectNode started) {
        JsonNode recorded = started.path("participantDetails");
        if (recorded.isArray() && !recorded.isEmpty()) {
            return (ArrayNode) recorded;
        }
        ArrayNode details = MAPPER.createArrayNode();
        for (JsonNode name : started.path("participants")) {
            ObjectNode detail = MAPPER.createObjectNode();
            detail.put("identity", name.asText());
            detail.put("name", name.asText());
            detail.putNull("version");
            detail.put("displayName", name.asText());
            details.add(detail);
        }
        return details;
    }

    private static long envLong(String name, long fallback) {
        try {
            return Long.parseLong(System.getenv(name));
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static int envInt(String name, int fallback) {
        try {
            return Integer.parseInt(System.getenv(name));
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
