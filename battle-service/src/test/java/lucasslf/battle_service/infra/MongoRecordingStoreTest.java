package lucasslf.battle_service.infra;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MongoRecordingStoreTest {

    @Test
    void extractsTypeAndRound() {
        String turn = "{\"type\":\"turn\",\"battleId\":\"b1\","
                + "\"round\":7,\"turn\":42,\"robots\":[]}";
        assertEquals("turn", MongoRecordingStore.eventType(turn));
        assertEquals(7, MongoRecordingStore.eventRound(turn));
        String started = "{\"type\":\"battle_started\",\"battleId\":\"b1\"}";
        assertEquals("battle_started",
                MongoRecordingStore.eventType(started));
        assertNull(MongoRecordingStore.eventRound(started));
        assertNull(MongoRecordingStore.eventType("not json"));
    }
}
