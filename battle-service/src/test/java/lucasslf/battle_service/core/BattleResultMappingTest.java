package lucasslf.battle_service.core;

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
}
