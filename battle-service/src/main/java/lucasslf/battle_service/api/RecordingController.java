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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * requested-round turn lines are JSON-parsed; the rest are
 * skipped by their fixed-order type prefix. The web server calls
 * it only after championship-service has authorized the battle
 * result for the viewer (private ladders stay private);
 * battle-service itself is not published outside the compose
 * network.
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
    private final int cacheMaxEntries = envInt(
            "RECORDING_CACHE_MAX_ENTRIES", 32);
    private final Semaphore buildPermits = new Semaphore(
            Math.max(1, envInt("RECORDING_MAX_CONCURRENT", 4)));
    private final Map<String, String> cache =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        Map.Entry<String, String> eldest) {
                    return size() > cacheMaxEntries;
                }
            };

    @Autowired
    RecordingStore recordingStore;

    @GetMapping(value = "/battles/{battleId}/recording",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> recording(
            @PathVariable UUID battleId,
            @RequestParam(defaultValue = "1") int round,
            @RequestParam(defaultValue = "2") int stride) {
        if (round < 1 || round > MAX_ROUND) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "round must be between 1 and " + MAX_ROUND);
        }
        if (stride < 1 || stride > 10) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "stride must be between 1 and 10");
        }
        String cacheKey = battleId + "/" + round + "/" + stride;
        String body;
        synchronized (cache) {
            body = cacheMaxEntries > 0 ? cache.get(cacheKey) : null;
        }
        if (body == null) {
            if (!buildPermits.tryAcquire()) {
                throw new ResponseStatusException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "too many replay requests, retry shortly");
            }
            try {
                JsonNode replay;
                try (Stream<String> events =
                        recordingStore.readLines(battleId)) {
                    replay = buildReplay(
                            battleId.toString(), events, round, stride);
                }
                if (replay == null) {
                    throw new ResponseStatusException(
                            HttpStatus.NOT_FOUND, "recording not found");
                }
                // Return the Jackson 2 tree as raw JSON: Boot 4's
                // web layer serializes with Jackson 3, which does
                // not understand Jackson 2 JsonNode internals.
                body = replay.toString();
            } finally {
                buildPermits.release();
            }
            if (cacheMaxEntries > 0) {
                synchronized (cache) {
                    cache.put(cacheKey, body);
                }
            }
        }
        // Private: battle-service is internal and the web tier
        // authorizes each viewer (private ladders stay private);
        // the header only lets that tier reuse a replay briefly.
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5))
                        .cachePrivate())
                .body(body);
    }

    static JsonNode buildReplay(
            String battleId, List<String> events, int round, int stride) {
        return buildReplay(battleId, events.stream(), round, stride);
    }

    /**
     * Build the visualizer payload from a stream of recording event
     * JSON lines: battle metadata plus the requested round's turn
     * frames, keeping every {@code stride}-th turn (and always the
     * round's last). Returns null when there is no battle_started
     * event. Consumes the stream; the caller closes it.
     */
    static JsonNode buildReplay(
            String battleId, Stream<String> events, int round, int stride) {
        ObjectNode[] started = {null};
        int[] rounds = {0};
        // One frame per turn, in turn order. A battle executed twice
        // (duplicate BattleCreated delivery) once stored two
        // recordings under the same battleId with overlapping seq
        // numbers; interleaving them made the replay flicker between
        // two timelines. First frame per turn wins.
        TreeMap<Integer, JsonNode> byTurn = new TreeMap<>();
        ArrayNode captureEvents = MAPPER.createArrayNode();
        // Issue #98: recordings are round-ordered and tens of MB;
        // once a later round starts, nothing for the requested
        // round follows, so stop reading instead of gunzipping the
        // whole battle per replay. Only when battle_started's
        // config carries the total rounds (the round picker needs
        // it); legacy recordings without it scan fully as before.
        // Scan events stay in the recording: the validator checks
        // them and the visualizer scan arc (#97) will read them.
        java.util.Iterator<String> iterator = events.iterator();
        while (iterator.hasNext()) {
            String event = iterator.next();
            // Prefix filter before JSON parsing: most lines are
            // shots/hits/other rounds' turns the visualizer drops.
            String type = MongoRecordingStore.eventType(event);
            boolean capture = "console".equals(type)
                    || "paint".equals(type)
                    || "robot_error".equals(type)
                    || "debug_properties".equals(type);
            boolean wanted = "battle_started".equals(type)
                    || "round_started".equals(type)
                    || ((("turn".equals(type) || capture))
                            && MongoRecordingStore.eventRound(event) != null
                            && MongoRecordingStore.eventRound(event) == round);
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
                case "battle_started" -> started[0] = (ObjectNode) node;
                case "round_started" -> rounds[0] = Math.max(
                        rounds[0], node.path("round").asInt(0));
                case "turn" -> byTurn.putIfAbsent(
                        node.path("turn").asInt(0), node);
                case "console", "paint", "robot_error",
                        "debug_properties" -> captureEvents.add(node);
                default -> {
                    // filtered above
                }
            }
            if ("round_started".equals(type)
                    && node.path("round").asInt(0) > round
                    && started[0] != null
                    && started[0].path("config").path("rounds")
                            .asInt(0) > 0) {
                break;
            }
        }
        if (started[0] == null) {
            return null;
        }
        ArrayNode frames = MAPPER.createArrayNode();
        long frameIndex = 0;
        for (JsonNode node : byTurn.values()) {
            if (frameIndex % stride == 0) {
                frames.add(node);
            }
            frameIndex++;
        }
        if (!byTurn.isEmpty()) {
            JsonNode lastFrame = byTurn.lastEntry().getValue();
            if (frames.isEmpty()
                    || frames.get(frames.size() - 1) != lastFrame) {
                frames.add(lastFrame);
            }
        }
        ObjectNode replay = MAPPER.createObjectNode();
        replay.put("battle_id", battleId);
        replay.set("config", started[0].path("config"));
        replay.set("participants", started[0].path("participants"));
        replay.put("round", round);
        replay.put("rounds", Math.max(Math.max(rounds[0], round),
                started[0].path("config").path("rounds").asInt(0)));
        replay.put("stride", stride);
        replay.set("frames", frames);
        replay.put("schemaVersion",
                started[0].path("schemaVersion").asInt(1));
        replay.set("events", captureEvents);
        return replay;
    }

    private static int envInt(String name, int fallback) {
        try {
            return Integer.parseInt(System.getenv(name));
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
