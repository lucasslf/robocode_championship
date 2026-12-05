package lucasslf.battle_service.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lucasslf.battle_service.infra.MongoRecordingStore;
import lucasslf.battle_service.infra.RecordingStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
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

    @Autowired
    RecordingStore recordingStore;

    @GetMapping(value = "/battles/{battleId}/recording",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> recording(
            @PathVariable UUID battleId,
            @RequestParam(defaultValue = "1") int round,
            @RequestParam(defaultValue = "2") int stride) {
        if (round < 1) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "round must be at least 1");
        }
        if (stride < 1 || stride > 10) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "stride must be between 1 and 10");
        }
        JsonNode replay;
        try (Stream<String> events = recordingStore.readLines(battleId)) {
            replay = buildReplay(battleId.toString(), events, round, stride);
        }
        if (replay == null) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "recording not found");
        }
        // Return the Jackson 2 tree as raw JSON: Boot 4's web layer
        // serializes with Jackson 3, which does not understand
        // Jackson 2 JsonNode internals.
        return ResponseEntity.ok(replay.toString());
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
        com.fasterxml.jackson.databind.node.ArrayNode captureEvents =
                MAPPER.createArrayNode();
        events.forEach(event -> {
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
                return;
            }
            JsonNode node;
            try {
                node = MAPPER.readTree(event);
            } catch (JsonProcessingException e) {
                return; // corrupt line: skip, never fail the replay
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
        });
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
        replay.put("rounds", Math.max(rounds[0], round));
        replay.put("stride", stride);
        replay.set("frames", frames);
        replay.put("schemaVersion",
                started[0].path("schemaVersion").asInt(1));
        replay.set("events", captureEvents);
        return replay;
    }
}
