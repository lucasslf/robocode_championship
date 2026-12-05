package lucasslf.battle_service.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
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

/**
 * Replay data for the web visualizer (app slice 10).
 *
 * <p>Recordings are stored one event per Mongo document and a full
 * battle is tens of MB, so this endpoint returns one round at a
 * time, downsampled by {@code stride} turns. The web server calls it
 * only after championship-service has authorized the battle result
 * for the viewer (private ladders stay private); battle-service
 * itself is not published outside the compose network.
 */
@RestController
@lucasslf.battle_service.ApiRole
public class RecordingController {

    static final String COLLECTION = "battle_recordings";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    MongoTemplate mongoTemplate;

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
        String id = battleId.toString();
        // Indexed type/round fields (see MongoRecordingStore) select
        // exactly the events the visualizer needs; regexing the event
        // JSON over a whole recording is far too slow.
        Criteria wanted = new Criteria().andOperator(
                Criteria.where("battleId").is(id),
                new Criteria().orOperator(
                        Criteria.where("type").is("battle_started"),
                        Criteria.where("type").is("round_started"),
                        new Criteria().andOperator(
                                Criteria.where("type").is("turn"),
                                Criteria.where("round").is(round))));
        Query query = new Query(wanted)
                .with(Sort.by(Sort.Direction.ASC, "seq"));
        query.fields().include("event").exclude("_id");
        List<Document> docs = mongoTemplate.find(
                query, Document.class, COLLECTION);
        List<String> events = docs.stream()
                .map(doc -> doc.getString("event"))
                .toList();
        JsonNode replay = buildReplay(id, events, round, stride);
        if (replay == null) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "recording not found");
        }
        // Return the Jackson 2 tree as raw JSON: Boot 4's web layer
        // serializes with Jackson 3, which does not understand
        // Jackson 2 JsonNode internals.
        return ResponseEntity.ok(replay.toString());
    }

    /**
     * Build the visualizer payload from recording event JSON lines:
     * battle metadata plus the requested round's turn frames, keeping
     * every {@code stride}-th turn (and always the round's last).
     * Returns null when there is no battle_started event.
     */
    static JsonNode buildReplay(
            String battleId, List<String> events, int round, int stride) {
        ObjectNode started = null;
        int rounds = 0;
        // One frame per turn, in turn order. A battle executed twice
        // (duplicate BattleCreated delivery) stores two recordings
        // under the same battleId with overlapping seq numbers;
        // interleaving them made the replay flicker between two
        // timelines. First frame per turn wins.
        TreeMap<Integer, JsonNode> byTurn = new TreeMap<>();
        for (String event : events) {
            JsonNode node;
            try {
                node = MAPPER.readTree(event);
            } catch (JsonProcessingException e) {
                continue; // corrupt line: skip, never fail the replay
            }
            String type = node.path("type").asText("");
            switch (type) {
                case "battle_started" -> started = (ObjectNode) node;
                case "round_started" -> rounds = Math.max(
                        rounds, node.path("round").asInt(0));
                case "turn" -> {
                    if (node.path("round").asInt(0) != round) {
                        break;
                    }
                    byTurn.putIfAbsent(node.path("turn").asInt(0), node);
                }
                default -> {
                    // shots/hits/errors are not visualizer frames
                }
            }
        }
        if (started == null) {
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
        replay.set("config", started.path("config"));
        replay.set("participants", started.path("participants"));
        replay.put("round", round);
        replay.put("rounds", Math.max(rounds, round));
        replay.put("stride", stride);
        replay.set("frames", frames);
        return replay;
    }
}
