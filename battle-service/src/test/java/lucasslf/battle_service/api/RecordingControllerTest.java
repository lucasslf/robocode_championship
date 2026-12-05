package lucasslf.battle_service.api;

import com.fasterxml.jackson.databind.JsonNode;
import lucasslf.battle_service.infra.RecordingStore;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
        // Default (no asserted ownership): no capture at all.
        JsonNode anonymous = RecordingController.buildReplay(
                "b1", events, 1, 1);
        assertEquals(0, anonymous.path("events").size());
        JsonNode replay = RecordingController.buildReplay(
                "b1", events, 1, 1, Set.of(0));
        assertEquals(2, replay.path("schemaVersion").asInt());
        assertEquals(1, replay.path("events").size());
        assertEquals("hi", replay.path("events").get(0)
                .path("text").asText());
    }

    @Test
    void captureGatedToAssertedParticipantOnly() {
        // Issue #153: console/paint/debug/stack traces only for
        // the participant the web tier asserts the viewer owns;
        // the opponent's robot_error stays as a timeline marker
        // with error details stripped.
        List<String> events = List.of(
                "{\"type\":\"battle_started\",\"schemaVersion\":2,"
                        + "\"battleId\":\"b1\",\"config\":{},"
                        + "\"participants\":[\"A\",\"B\"]}",
                "{\"type\":\"round_started\",\"round\":1}",
                turn(1, 0),
                "{\"type\":\"console\",\"round\":1,\"turn\":0,"
                        + "\"robot\":\"A\",\"text\":\"mine\"}",
                "{\"type\":\"console\",\"round\":1,\"turn\":0,"
                        + "\"robot\":\"B\",\"text\":\"theirs\"}",
                "{\"type\":\"paint\",\"round\":1,\"turn\":0,"
                        + "\"robot\":\"B\",\"ops\":[{\"op\":\"line\"}]}",
                "{\"type\":\"debug_properties\",\"round\":1,"
                        + "\"turn\":0,\"robot\":\"B\","
                        + "\"properties\":{\"k\":\"v\"}}",
                "{\"type\":\"robot_error\",\"round\":1,\"turn\":0,"
                        + "\"robot\":\"A\",\"error\":\"mine-err\","
                        + "\"stackTrace\":\"mine-trace\"}",
                "{\"type\":\"robot_error\",\"round\":1,\"turn\":0,"
                        + "\"robot\":\"B\",\"error\":\"theirs-err\","
                        + "\"stackTrace\":\"theirs-trace\"}");
        JsonNode replay = RecordingController.buildReplay(
                "b1", events, 1, 1, Set.of(0));
        assertEquals(2, replay.path("events").size());
        String payload = replay.toString();
        assertTrue(payload.contains("mine"), payload);
        assertTrue(!payload.contains("theirs"), payload);
        // Both errors remain timeline markers; only A's details.
        assertEquals(2, replay.path("timelineEvents").size());
        assertTrue(payload.contains("mine-trace"), payload);
        // Non-owner of both: no capture payload at all.
        JsonNode guest = RecordingController.buildReplay(
                "b1", events, 1, 1, Set.of());
        assertEquals(0, guest.path("events").size());
        assertTrue(!guest.toString().contains("mine"), guest.toString());
        assertEquals(2, guest.path("timelineEvents").size());
    }

    @Test
    void captureDedupedCappedAndFlagged() {
        // Issue #152: duplicated recordings must not double
        // capture, and the payload is capped with a flag.
        List<String> events = new ArrayList<>(List.of(
                "{\"type\":\"battle_started\",\"schemaVersion\":2,"
                        + "\"battleId\":\"b1\",\"config\":{},"
                        + "\"participants\":[\"A\",\"B\"]}",
                "{\"type\":\"round_started\",\"round\":1}",
                turn(1, 0)));
        String dup = "{\"type\":\"console\",\"round\":1,\"turn\":0,"
                + "\"robot\":\"A\",\"text\":\"dup\"}";
        events.add(dup);
        events.add(dup);
        for (int i = 0; i < RecordingController.MAX_CAPTURE_EVENTS;
                i++) {
            events.add("{\"type\":\"console\",\"round\":1,\"turn\":"
                    + i + ",\"robot\":\"A\",\"text\":\"line-"
                    + i + "\"}");
        }
        JsonNode replay = RecordingController.buildReplay(
                "b1", events, 1, 1, Set.of(0));
        assertEquals(RecordingController.MAX_CAPTURE_EVENTS,
                replay.path("events").size());
        assertTrue(replay.path("captureTruncated").asBoolean());
    }

    @Test
    void roundEndedTurnNormalizedAndBattleResultsIncluded() {
        // F8/F11: round_ended carries `turns`; the payload must
        // expose it as `turn` so markers seek to the round end.
        // battle_ended proves actual rounds (match-killed battle:
        // config says 35, only 1 round started) and carries results.
        List<String> events = List.of(
                "{\"type\":\"battle_started\",\"config\":{\"rounds\":35},"
                        + "\"participants\":[\"A\",\"B\"]}",
                "{\"type\":\"round_started\",\"round\":1}",
                turn(1, 0), turn(1, 1),
                "{\"type\":\"round_ended\",\"round\":1,\"turns\":1,"
                        + "\"winner\":null}",
                "{\"type\":\"battle_ended\",\"endReason\":\"inconclusive\","
                        + "\"results\":[{\"robotName\":\"A\","
                        + "\"totalScore\":10}]}");
        JsonNode replay = RecordingController.buildReplay(
                "b1", events, 1, 1);
        assertEquals(1, replay.path("rounds").asInt());
        JsonNode roundEnded = replay.path("timelineEvents").get(0);
        assertEquals("round_ended", roundEnded.path("type").asText());
        assertEquals(1, roundEnded.path("turn").asInt());
        assertEquals(10, replay.path("battleResults").get(0)
                .path("totalScore").asInt());
    }

    @Test
    void timelineCapKeepsImportantTailAndFlagsTruncation() {
        // F8: shot spam must not push death/round-end out.
        List<String> events = new ArrayList<>(List.of(
                "{\"type\":\"battle_started\",\"config\":{},"
                        + "\"participants\":[\"A\",\"B\"]}",
                "{\"type\":\"round_started\",\"round\":1}",
                turn(1, 0)));
        for (int i = 0; i < 10_050; i++) {
            events.add("{\"type\":\"shot\",\"round\":1,\"turn\":" + i
                    + ",\"robot\":\"A\",\"power\":1}");
        }
        events.add("{\"type\":\"death\",\"round\":1,\"turn\":10050,"
                + "\"robot\":\"B\",\"killer\":\"A\",\"cause\":\"bullet\"}");
        events.add("{\"type\":\"round_ended\",\"round\":1,"
                + "\"turns\":10050,\"winner\":\"A\"}");
        JsonNode replay = RecordingController.buildReplay(
                "b1", events, 1, 1);
        assertTrue(replay.path("timelineTruncated").asBoolean());
        JsonNode timeline = replay.path("timelineEvents");
        assertEquals(10_000, timeline.size());
        assertEquals("death",
                timeline.get(timeline.size() - 2).path("type").asText());
        assertEquals("round_ended",
                timeline.get(timeline.size() - 1).path("type").asText());
    }

    @Test
    void nonObjectBattleStartedIsSkippedNotFatal() {
        JsonNode replay = RecordingController.buildReplay("b1", List.of(
                "\"not-an-object\"",
                "{\"type\":\"battle_started\",\"config\":{},"
                        + "\"participants\":[\"A\",\"B\"]}",
                "{\"type\":\"round_started\",\"round\":1}",
                turn(1, 0)), 1, 1);
        // The corrupt line has no type prefix, so it is skipped;
        // the real battle_started still builds a replay.
        assertEquals("A", replay.path("participants").get(0).asText());
    }

    @Test
    void parseCaptureRejectsAnythingButIndices() {
        assertEquals(Set.of(), RecordingController.parseCapture(""));
        assertEquals(Set.of(0), RecordingController.parseCapture("0"));
        assertEquals(Set.of(0, 1),
                RecordingController.parseCapture("0,1"));
        assertThrows(ResponseStatusException.class,
                () -> RecordingController.parseCapture("2"));
        assertThrows(ResponseStatusException.class,
                () -> RecordingController.parseCapture("all"));
    }

    private static RecordingController controllerCounting(
            AtomicInteger reads) {
        RecordingStore store = new RecordingStore() {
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
        return new RecordingController(store);
    }

    @Test
    void cachesReplayAndSetsPrivateCacheHeaders() {
        AtomicInteger reads = new AtomicInteger();
        RecordingController controller = controllerCounting(reads);
        UUID battleId = UUID.randomUUID();
        var first = controller.recording(battleId, 1, 2, "");
        var second = controller.recording(battleId, 1, 2, "");
        assertEquals(first.getBody(), second.getBody());
        // Second request served from cache: recording parsed once.
        assertEquals(1, reads.get());
        // Different capture rights are a different payload: never
        // serve an owner's cached replay to a non-owner.
        controller.recording(battleId, 1, 2, "0");
        assertEquals(2, reads.get());
        String cacheControl = first.getHeaders()
                .getCacheControl();
        assertTrue(cacheControl.contains("private"), cacheControl);
        assertTrue(cacheControl.contains("max-age=300"), cacheControl);
    }

    @Test
    void etagConditionalRequestReturns304() {
        RecordingController controller =
                controllerCounting(new AtomicInteger());
        UUID battleId = UUID.randomUUID();
        var first = controller.recording(battleId, 1, 2, "");
        String etag = first.getHeaders().getETag();
        assertTrue(etag != null && etag.startsWith("\""), etag);
        var second = controller.recording(battleId, 1, 2, "", etag);
        assertEquals(HttpStatus.NOT_MODIFIED, second.getStatusCode());
    }

    @Test
    void roundBeyondRecordingIs404() {
        RecordingController controller =
                controllerCounting(new AtomicInteger());
        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> controller.recording(UUID.randomUUID(), 2, 2, ""));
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
                        RecordingController.MAX_ROUND + 1, 2, ""));
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
    }

    /** #162: replay cache is bounded by bytes, not only entries. */
    @Test
    void cacheEvictsByBytes() {
        RecordingController controller =
                new RecordingController(32, 10);
        controller.cachePut("a", "123456");
        controller.cachePut("b", "123456");
        // 12 bytes over the 10-byte cap: eldest evicted.
        assertNull(controller.cacheGet("a"));
        assertEquals("123456", controller.cacheGet("b"));
        assertTrue(controller.cacheBytes() <= 10);
        // A body larger than the whole cap is never cached.
        controller.cachePut("big", "12345678901");
        assertNull(controller.cacheGet("big"));
    }

    /** Watch-link hiding: existence check returns only the ids
     * whose recording is still stored, deduped. */
    @Test
    void recordingsExistReturnsStoredSubset() throws Exception {
        UUID stored = UUID.randomUUID();
        UUID purged = UUID.randomUUID();
        RecordingStore store = new RecordingStore() {
            @Override
            public void write(UUID battleId, List<String> events) {
            }

            @Override
            public Stream<String> readLines(UUID battleId) {
                return Stream.empty();
            }

            @Override
            public boolean exists(UUID battleId) {
                return battleId.equals(stored);
            }

            @Override
            public void delete(UUID battleId) {
            }

            @Override
            public List<RecordingInfo> list() {
                return List.of();
            }
        };
        RecordingController controller = new RecordingController(store);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        JsonNode request = mapper.readTree(
                "{\"battle_ids\":[\"" + purged + "\",\"" + stored
                        + "\",\"" + stored + "\"]}");
        JsonNode body = mapper.readTree(
                controller.recordingsExist(request).getBody());
        assertEquals(1, body.path("existing_battle_ids").size());
        assertEquals(stored.toString(),
                body.path("existing_battle_ids").get(0).asText());

        JsonNode bad = mapper.readTree(
                "{\"battle_ids\":[\"not-a-uuid\"]}");
        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> controller.recordingsExist(bad));
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
    }
}
