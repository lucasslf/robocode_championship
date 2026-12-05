package lucasslf.battle_service.api;

import com.fasterxml.jackson.databind.JsonNode;
import lucasslf.battle_service.infra.RecordingStore;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        assertEquals(35, replay.path("rounds").asInt());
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
        // requested round's turns become frames and its shot is a
        // timeline event; other rounds are skipped.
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
        assertEquals(1, replay.path("timelineEvents").size());
    }

    @Test
    void exposesTimelineEventsAndParticipantDetails() {
        List<String> events = List.of(
                "{\"type\":\"battle_started\",\"battleId\":\"b1\","
                        + "\"config\":{},\"participants\":[\"A\",\"B\"],"
                        + "\"participantDetails\":["
                        + "{\"name\":\"A\",\"version\":\"1.2\","
                        + "\"displayName\":\"A 1.2\"},"
                        + "{\"name\":\"B\",\"version\":null,"
                        + "\"displayName\":\"B\"}]}",
                "{\"type\":\"round_started\",\"round\":1}",
                turn(1, 0),
                "{\"type\":\"shot\",\"round\":1,\"turn\":0,"
                        + "\"robot\":\"A\",\"power\":2}",
                "{\"type\":\"scan\",\"round\":1,\"turn\":0,"
                        + "\"scanner\":\"A\",\"target\":\"B\"}",
                "{\"type\":\"death\",\"round\":1,\"turn\":0,"
                        + "\"robot\":\"B\",\"killer\":\"A\","
                        + "\"cause\":\"bullet\"}",
                "{\"type\":\"round_ended\",\"round\":1,\"turns\":1,"
                        + "\"winner\":\"A\"}",
                "{\"type\":\"round_started\",\"round\":2}",
                "{\"type\":\"shot\",\"round\":2,\"turn\":0,"
                        + "\"robot\":\"B\",\"power\":1}",
                turn(2, 0));
        JsonNode replay = RecordingController.buildReplay("b1", events, 1, 1);
        assertEquals(2, replay.path("rounds").asInt());
        assertEquals("1.2", replay.path("participantDetails")
                .get(0).path("version").asText());
        // Shot + death + round_ended; scan and round 2 excluded.
        assertEquals(3, replay.path("timelineEvents").size());
        assertEquals("death", replay.path("timelineEvents")
                .get(1).path("type").asText());
    }

    @Test
    void participantDetailsSynthesizedForOldRecordings() {
        JsonNode replay = RecordingController.buildReplay("b1", List.of(
                "{\"type\":\"battle_started\",\"config\":{},"
                        + "\"participants\":[\"A\",\"B\"]}",
                "{\"type\":\"round_started\",\"round\":1}",
                turn(1, 0)), 1, 1);
        assertEquals("A", replay.path("participantDetails")
                .get(0).path("displayName").asText());
        assertTrue(replay.path("participantDetails")
                .get(0).path("version").isNull());
    }

    @Test
    void outOfRangeRoundIsNullNotFabricated() {
        List<String> events = List.of(
                "{\"type\":\"battle_started\",\"config\":{},"
                        + "\"participants\":[\"A\",\"B\"]}",
                "{\"type\":\"round_started\",\"round\":1}",
                turn(1, 0));
        assertNull(RecordingController.buildReplay("b1", events, 99, 1));
    }

    @Test
    void stopsReadingAfterRequestedRound() {
        // Issue #98: with config rounds known, the stream is not
        // consumed past the next round_started.
        AtomicInteger consumed = new AtomicInteger();
        Stream<String> events = Stream.of(
                        "{\"type\":\"battle_started\",\"battleId\":\"b1\","
                                + "\"config\":{\"rounds\":35},"
                                + "\"participants\":[\"A\",\"B\"]}",
                        "{\"type\":\"round_started\",\"round\":1}",
                        turn(1, 0), turn(1, 1),
                        "{\"type\":\"round_started\",\"round\":2}",
                        turn(2, 0), turn(2, 1))
                .peek(event -> consumed.incrementAndGet());
        JsonNode replay = RecordingController.buildReplay(
                "b1", events, 1, 1);
        assertEquals(35, replay.path("rounds").asInt());
        assertEquals(2, replay.path("frames").size());
        assertEquals(5, consumed.get());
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

    private static RecordingController controllerCounting(
            AtomicInteger reads) {
        RecordingController controller = new RecordingController();
        controller.recordingStore = new RecordingStore() {
            @Override
            public void write(UUID battleId, List<String> events) {
            }

            @Override
            public Stream<String> readLines(UUID battleId) {
                reads.incrementAndGet();
                return Stream.of(
                        "{\"type\":\"battle_started\","
                                + "\"battleId\":\"b1\",\"config\":{},"
                                + "\"participants\":[\"A\",\"B\"]}",
                        "{\"type\":\"round_started\",\"round\":1}",
                        turn(1, 0));
            }

            @Override
            public boolean exists(UUID battleId) {
                return true;
            }

            @Override
            public void delete(UUID battleId) {
            }

            @Override
            public List<RecordingInfo> list() {
                return List.of(new RecordingInfo(
                        "b1", Instant.EPOCH));
            }
        };
        return controller;
    }

    @Test
    void cachesReplayAndSetsPrivateCacheHeaders() {
        AtomicInteger reads = new AtomicInteger();
        RecordingController controller = controllerCounting(reads);
        UUID battleId = UUID.randomUUID();
        var first = controller.recording(battleId, 1, 2);
        var second = controller.recording(battleId, 1, 2);
        assertEquals(first.getBody(), second.getBody());
        // Second request served from cache: recording parsed once.
        assertEquals(1, reads.get());
        String cacheControl = first.getHeaders()
                .getCacheControl();
        assertTrue(cacheControl.contains("private"), cacheControl);
        assertTrue(cacheControl.contains("max-age=300"), cacheControl);
    }

    @Test
    void roundBeyondRecordingIs404() {
        RecordingController controller =
                controllerCounting(new AtomicInteger());
        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> controller.recording(UUID.randomUUID(), 2, 2));
        assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
    }

    @Test
    void rejectsOutOfRangeRound() {
        RecordingController controller =
                controllerCounting(new AtomicInteger());
        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> controller.recording(
                        UUID.randomUUID(),
                        RecordingController.MAX_ROUND + 1, 2));
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
    }
}
