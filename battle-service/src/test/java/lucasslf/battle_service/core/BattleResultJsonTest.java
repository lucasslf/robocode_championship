package lucasslf.battle_service.core;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the JSON contract between robocode-battle-runner and BattleManager:
 * the runner prints one {"BattleResult": {...}} line per robot, with every
 * value a quoted string, and BattleManager parses it with Jackson into a
 * Map<String, BattleResult> keyed by "BattleResult".
 */
class BattleResultJsonTest {

    // One runner stdout line, exactly as robocode-battle-runner prints it.
    private static String runnerLine(String robotName, int score) {
        return "{\"BattleResult\":{"
                + "\"battleId\":\"" + UUID.randomUUID() + "\""
                + ", \"robotName\":\"" + robotName + "\""
                + ", \"score\":\"" + score + "\""
                + ", \"survival\":\"1238\""
                + ", \"survivalBonus\":\"200\""
                + ", \"bulletDamage\":\"4117\""
                + ", \"ramDamageTimes2\":\"0\""
                + ", \"ramBonus\":\"0\""
                + ", \"firsts\":\"25\""
                + ", \"seconds\":\"25\""
                + "}}";
    }

    private static Map<String, BattleResult> parse(String line) throws Exception {
        return new ObjectMapper().readValue(
                line, new TypeReference<Map<String, BattleResult>>() {});
    }

    @Test
    void parsesRunnerLineAsBattleManagerDoes() throws Exception {
        Map<String, BattleResult> mapResult = parse(runnerLine("smoke.SmokeBotA", 7531));

        BattleResult result = mapResult.get("BattleResult");
        assertNotNull(result);
        assertEquals("smoke.SmokeBotA", result.getRobotName());
        assertEquals(7531, result.getScore());
        assertEquals(1238, result.getSurvival());
        assertEquals(4117, result.getBulletDamage());
        assertEquals(25, result.getFirsts());
    }

    @Test
    void twoRunnerLinesKeyByRobotName() throws Exception {
        Map<String, BattleResult> results = new HashMap<>();
        for (String line : new String[]{
                runnerLine("smoke.SmokeBotA", 7531),
                runnerLine("smoke.SmokeBotB", 6137)}) {
            Map<String, BattleResult> parsed = parse(line);
            results.put(parsed.get("BattleResult").getRobotName(),
                    parsed.get("BattleResult"));
        }

        assertEquals(2, results.size());
        assertEquals(7531, results.get("smoke.SmokeBotA").getScore());
        assertEquals(6137, results.get("smoke.SmokeBotB").getScore());
    }
}
