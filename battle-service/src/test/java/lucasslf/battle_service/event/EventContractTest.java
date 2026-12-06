package lucasslf.battle_service.event;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Decodes the canonical contracts/ fixtures (issue #101). */
class EventContractTest {
    private Map<String, Object> load(String name) throws Exception {
        Path path = Path.of("..", "contracts", name);
        if (!Files.exists(path)) {
            path = Path.of("contracts", name);
        }
        return new ObjectMapper().readValue(
                Files.readString(path),
                new TypeReference<Map<String, Object>>() {});
    }

    @Test
    void battleCreatedContract() throws Exception {
        Map<String, Object> map = load("battle-created.json");
        assertEquals("BattleCreated", map.get("event"));
        assertEquals(35, map.get("rounds"));
        assertEquals(2, map.get("attempt"));
        assertTrue(((String) map.get("robot_1_jar_sha256")).length() == 64);
        // Every key KafkaConsumer reads must be present.
        for (String key : new String[]{"id", "battle_id",
                "championship_id", "robot_1", "robot_2",
                "robot_1_url", "robot_2_url", "robot_1_name",
                "robot_2_name", "rounds", "robot_1_jar_sha256",
                "robot_2_jar_sha256", "attempt"}) {
            assertTrue(map.containsKey(key), key);
        }
    }

    @Test
    void battleFailedContract() throws Exception {
        Map<String, Object> map = load("battle-failed.json");
        assertEquals("BattleFailed", map.get("event"));
        assertEquals(1, map.get("attempt"));
        assertEquals("queue_full", map.get("failure_reason"));
        for (String key : new String[]{"id", "battle_id",
                "championship_id", "robot_1", "robot_2", "attempt",
                "failure_reason", "created_at"}) {
            assertTrue(map.containsKey(key), key);
        }
    }

    @Test
    void robotCreatedContract() throws Exception {
        Map<String, Object> map = load("robot-created.json");
        assertEquals("RobotCreated", map.get("event"));
        for (String key : new String[]{"id", "robot_id",
                "robot_name", "robot_url", "jar_sha256"}) {
            assertTrue(map.containsKey(key), key);
        }
    }
}
