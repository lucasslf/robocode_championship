package lucasslf.battle_service.api;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class RecordingControllerTest {

    private static String turn(int round, int turn) {
        return "{\"type\":\"turn\",\"battleId\":\"b1\",\"round\":" + round
                + ",\"turn\":" + turn
                + ",\"robots\":[],\"bullets\":[]}";
    }

    @Test
    void buildsRoundReplayWithStrideAndLastFrame() {
        List<String> events = List.of(
                "{\"type\":\"battle_started\",\"battleId\":\"b1\","
                        + "\"config\":{\"battlefieldWidth\":800,"
                        + "\"battlefieldHeight\":600,\"rounds\":35},"
                        + "\"participants\":[\"A\",\"B\"]}",
                "{\"type\":\"round_started\",\"battleId\":\"b1\",\"round\":1}",
                turn(1, 0), turn(1, 1), turn(1, 2), turn(1, 3), turn(1, 4),
                "{\"type\":\"round_started\",\"battleId\":\"b1\",\"round\":2}",
                turn(2, 0));
        JsonNode replay = RecordingController.buildReplay("b1", events, 1, 2);
        assertEquals("b1", replay.path("battle_id").asText());
        assertEquals(800, replay.path("config")
                .path("battlefieldWidth").asInt());
        assertEquals(2, replay.path("rounds").asInt());
        assertEquals(3, replay.path("frames").size());
        assertEquals(0, replay.path("frames").get(0).path("turn").asInt());
        assertEquals(2, replay.path("frames").get(1).path("turn").asInt());
        assertEquals(4, replay.path("frames").get(2).path("turn").asInt());
    }

    @Test
    void duplicateRecordingsInterleavedStillReplayInTurnOrder() {
        // Two executions of the same battle stored under one id:
        // frames arrive interleaved and out of order.
        List<String> events = List.of(
                "{\"type\":\"battle_started\",\"battleId\":\"b1\","
                        + "\"config\":{},\"participants\":[\"A\",\"B\"]}",
                turn(1, 0), turn(1, 0), turn(1, 2), turn(1, 1),
                turn(1, 4), turn(1, 3), turn(1, 6), turn(1, 5));
        JsonNode replay = RecordingController.buildReplay("b1", events, 1, 2);
        assertEquals(4, replay.path("frames").size());
        assertEquals(0, replay.path("frames").get(0).path("turn").asInt());
        assertEquals(2, replay.path("frames").get(1).path("turn").asInt());
        assertEquals(4, replay.path("frames").get(2).path("turn").asInt());
        assertEquals(6, replay.path("frames").get(3).path("turn").asInt());
    }

    @Test
    void buildsReplayFromStreamSkippingIrrelevantEvents() {
        // Slice 6: replay streams the gzipped JSONL and only the
        // requested round's turns become frames; shots/hits/other
        // rounds are skipped without JSON parsing.
        java.util.stream.Stream<String> events =
                java.util.stream.Stream.of(
                        "{\"type\":\"battle_started\",\"battleId\":\"b1\","
                                + "\"config\":{},\"participants\":[\"A\",\"B\"]}",
                        "{\"type\":\"round_started\",\"round\":1}",
                        turn(1, 0),
                        "{\"type\":\"shot\",\"round\":1,\"turn\":0}",
                        turn(1, 1), turn(1, 2),
                        "{\"type\":\"round_started\",\"round\":2}",
                        turn(2, 0));
        JsonNode replay = RecordingController.buildReplay(
                "b1", events, 1, 2);
        assertEquals(2, replay.path("rounds").asInt());
        assertEquals(2, replay.path("frames").size());
        assertEquals(0, replay.path("frames").get(0).path("turn").asInt());
        assertEquals(2, replay.path("frames").get(1).path("turn").asInt());
    }

    @Test
    void missingRecordingIsNull() {
        assertNull(RecordingController.buildReplay(
                "b1", List.of(turn(1, 0)), 1, 2));
    }

    @Test
    void includesCaptureEventsForRequestedRound() {
        List<String> events = List.of(
                "{\"type\":\"battle_started\",\"schemaVersion\":2,"
                        + "\"battleId\":\"b1\",\"config\":{},"
                        + "\"participants\":[\"A\",\"B\"]}",
                "{\"type\":\"round_started\",\"battleId\":\"b1\",\"round\":1}",
                turn(1, 0),
                "{\"type\":\"console\",\"battleId\":\"b1\",\"round\":1,"
                        + "\"turn\":0,\"robot\":\"A\",\"text\":\"hi\"}",
                "{\"type\":\"console\",\"battleId\":\"b1\",\"round\":2,"
                        + "\"turn\":0,\"robot\":\"A\",\"text\":\"other\"}");
        JsonNode replay = RecordingController.buildReplay("b1", events, 1, 1);
        assertEquals(2, replay.path("schemaVersion").asInt());
        assertEquals(1, replay.path("events").size());
        assertEquals("hi", replay.path("events").get(0)
                .path("text").asText());
    }
}
