package lucasslf.battle_service.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lucasslf.battle_service.event.BattleFinishedEvent;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the mapping from the engine's BattleResult to the
 * BattleFinished payload: same fields, same values, same meaning.
 * (The old test in this file pinned the JSON contract between the
 * robocode-battle-runner process and BattleManager; slice 9 deleted
 * the runner, so there is no JSON line to parse anymore — the
 * mapping is the contract now.)
 */
class BattleResultMappingTest {

    @Test
    void mapsEngineResultToServiceResult() {
        UUID battleId = UUID.randomUUID();
        lucasslf.battle_engine.BattleResult engineResult =
                new lucasslf.battle_engine.BattleResult(
                        battleId, "smoke.SmokeBotA", 7531, 1238, 200,
                        4117, 0, 0, 25, 25);

        BattleResult result = BattleManager.toBattleResult(engineResult);

        assertEquals(battleId.toString(), result.getBattleId());
        assertEquals("smoke.SmokeBotA", result.getRobotName());
        assertEquals(7531, result.getScore());
        assertEquals(1238, result.getSurvival());
        assertEquals(200, result.getSurvivalBonus());
        assertEquals(4117, result.getBulletDamage());
        assertEquals(0, result.getRamDamageTimes2());
        assertEquals(0, result.getRamBonus());
        assertEquals(25, result.getFirsts());
        assertEquals(25, result.getSeconds());
    }

    /**
     * Adversarial review 2026-12-04: a robot name with a quote or
     * backslash used to produce invalid JSON (hand-rolled
     * concatenation) and the result vanished downstream. Jackson
     * must escape it, and scores must be numbers, not strings.
     */
    @Test
    void quoteInRobotNameSerializesAsValidJson() throws Exception {
        UUID battleId = UUID.randomUUID();
        String nastyName = "evil\"Bot\\Name";
        BattleResult result1 = new BattleResult(
                battleId.toString(), nastyName, 100, 50, 10, 40, 0, 0, 1, 0);
        BattleResult result2 = new BattleResult(
                battleId.toString(), "test.B", 0, 0, 0, 0, 0, 0, 0, 1);
        BattleFinishedEvent event = new BattleFinishedEvent(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                result1, result2);

        JsonNode node = new ObjectMapper().readTree(event.toJson());

        assertEquals("BattleFinished", node.path("event").asText());
        assertEquals(battleId.toString(), node.path("battle_id").asText());
        JsonNode r1 = node.path("battle_result_robot_1");
        assertEquals(nastyName, r1.path("robot_name").asText());
        assertTrue(r1.path("score").isNumber());
        assertEquals(100, r1.path("score").asInt());
        assertFalse(r1.path("forfeit").asBoolean());
        // Engine stdout line escapes the same way.
        String engineLine = new lucasslf.battle_engine.BattleResult(
                battleId, nastyName, 100, 50, 10, 40, 0, 0, 1, 0).toString();
        JsonNode engineNode = new ObjectMapper().readTree(engineLine)
                .path("BattleResult");
        assertEquals(nastyName, engineNode.path("robotName").asText());
        assertTrue(engineNode.path("score").isNumber());
    }
}
