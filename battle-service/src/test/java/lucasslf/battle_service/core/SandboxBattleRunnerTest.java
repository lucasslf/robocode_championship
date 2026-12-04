package lucasslf.battle_service.core;

import lucasslf.battle_engine.BattleConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Battle-runner slice 1: result-line parsing, environment
 * scrubbing, deadline/heap env parsing, and the process
 * deadline kill — all without Docker or a real engine jar.
 */
class SandboxBattleRunnerTest {

    private static String resultLine(UUID battleId, String robot, int score) {
        return "{\"BattleResult\":{\"battleId\":\"" + battleId
                + "\", \"robotName\":\"" + robot
                + "\", \"score\":\"" + score
                + "\", \"survival\":\"10\", \"survivalBonus\":\"20\""
                + ", \"bulletDamage\":\"30\", \"ramDamageTimes2\":\"4\""
                + ", \"ramBonus\":\"5\", \"firsts\":\"6\", \"seconds\":\"7\"}}";
    }

    @Test
    void parsesTwoResultsIgnoringRobotStdoutNoise() throws Exception {
        UUID battleId = UUID.randomUUID();
        List<BattleResult> results = SandboxBattleRunner.parseResults(List.of(
                "robot chatter on stdout",
                resultLine(battleId, "test.BotA", 7531),
                "noise {\"BattleResult\": not at line start, ignored",
                resultLine(battleId, "test.BotB", 1234),
                ""), battleId);

        assertEquals(2, results.size());
        assertEquals("test.BotA", results.get(0).getRobotName());
        assertEquals(7531, results.get(0).getScore());
        assertEquals(10, results.get(0).getSurvival());
        assertEquals(30, results.get(0).getBulletDamage());
        assertEquals("test.BotB", results.get(1).getRobotName());
        assertEquals(1234, results.get(1).getScore());
    }

    @Test
    void rejectsWrongBattleIdAndWrongResultCount() {
        UUID battleId = UUID.randomUUID();
        assertThrows(IOException.class, () -> SandboxBattleRunner.parseResults(
                List.of(resultLine(UUID.randomUUID(), "test.BotA", 1),
                        resultLine(battleId, "test.BotB", 2)), battleId));
        assertThrows(IOException.class, () -> SandboxBattleRunner.parseResults(
                List.of(resultLine(battleId, "test.BotA", 1)), battleId));
        assertThrows(IOException.class, () -> SandboxBattleRunner.parseResults(
                List.of(resultLine(battleId, "test.BotA", 1),
                        resultLine(battleId, "test.BotB", 2),
                        resultLine(battleId, "test.BotC", 3)), battleId));
        assertThrows(IOException.class, () -> SandboxBattleRunner.parseResults(
                List.of("no results here"), battleId));
    }

    @Test
    void scrubbedEnvironmentCarriesNoInheritedSecrets(@TempDir Path tempDir) {
        Map<String, String> env = SandboxBattleRunner.scrubbedEnvironment(tempDir);
        assertEquals(tempDir.toString(), env.get("HOME"));
        assertEquals(tempDir.toString(), env.get("TMPDIR"));
        assertTrue(env.containsKey("PATH"));
        // Nothing credential-shaped, and no JVM options leak.
        for (String key : env.keySet()) {
            assertFalse(key.contains("PASSWORD"), key);
            assertFalse(key.contains("SECRET"), key);
            assertFalse(key.contains("TOKEN"), key);
            assertNotEquals("JAVA_TOOL_OPTIONS", key);
        }
        assertEquals(4, env.size());
    }

    @Test
    void deadlineAndHeapEnvParsing() {
        assertEquals(Duration.ofSeconds(180),
                SandboxBattleRunner.deadlineFromEnv(Map.of()));
        assertEquals(Duration.ofSeconds(45), SandboxBattleRunner.deadlineFromEnv(
                Map.of("BATTLE_DEADLINE_SECONDS", "45")));
        assertEquals(Duration.ofSeconds(180), SandboxBattleRunner.deadlineFromEnv(
                Map.of("BATTLE_DEADLINE_SECONDS", "soon")));
        assertEquals(Duration.ofSeconds(180), SandboxBattleRunner.deadlineFromEnv(
                Map.of("BATTLE_DEADLINE_SECONDS", "-5")));

        assertEquals("512m", SandboxBattleRunner.xmxFromEnv(Map.of()));
        assertEquals("1g", SandboxBattleRunner.xmxFromEnv(
                Map.of("BATTLE_SANDBOX_XMX", "1g")));
        // Flag-smuggling attempts fall back to the default.
        assertEquals("512m", SandboxBattleRunner.xmxFromEnv(
                Map.of("BATTLE_SANDBOX_XMX", "512m -Dfoo=bar")));
    }

    @Test
    void commandCarriesHeapCapAndConfig(@TempDir Path tempDir) {
        UUID battleId = UUID.randomUUID();
        BattleConfig config = BattleConfig.builder()
                .seed(42).rounds(10).battlefieldWidth(800).battlefieldHeight(600)
                .build();
        List<String> command = SandboxBattleRunner.buildCommand(
                Path.of("/usr/bin/java"), "512m", Path.of("/battle-engine.jar"),
                tempDir, battleId,
                Path.of("robots/a.jar"), Path.of("robots/b.jar"),
                config, tempDir.resolve("recording.jsonl"));

        assertTrue(command.contains("-Xmx512m"), command.toString());
        assertTrue(command.contains("-jar"), command.toString());
        assertTrue(command.contains("/battle-engine.jar"), command.toString());
        assertTrue(command.contains(battleId.toString()), command.toString());
        assertTrue(command.contains("--seed") && command.contains("42"),
                command.toString());
        assertTrue(command.contains("--rounds") && command.contains("10"),
                command.toString());
        assertTrue(command.contains("--recording"), command.toString());
        // Robot jars are absolutized: the sandbox cwd is the temp dir.
        assertTrue(command.stream().anyMatch(arg -> arg.endsWith("robots/a.jar")
                && Path.of(arg).isAbsolute()), command.toString());
    }

    @Test
    void executeKillsProcessAtDeadline(@TempDir Path tempDir) throws Exception {
        Path stdout = tempDir.resolve("stdout.log");
        Path stderr = tempDir.resolve("stderr.log");
        long started = System.nanoTime();
        SandboxBattleRunner.ProcessOutcome outcome = SandboxBattleRunner.execute(
                List.of("/bin/sh", "-c", "echo started; sleep 30"),
                tempDir,
                SandboxBattleRunner.scrubbedEnvironment(tempDir),
                Duration.ofMillis(500),
                stdout, stderr, null);
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertTrue(outcome.timedOut());
        assertTrue(elapsedMillis < 15_000,
                "deadline kill took " + elapsedMillis + "ms");
        assertTrue(Files.readString(stdout).contains("started"));
    }

    @Test
    void executeRunsWithScrubbedEnvironmentOnly(@TempDir Path tempDir) throws Exception {
        Path stdout = tempDir.resolve("stdout.log");
        Path stderr = tempDir.resolve("stderr.log");
        SandboxBattleRunner.ProcessOutcome outcome = SandboxBattleRunner.execute(
                List.of("/bin/sh", "-c",
                        "echo \"HOME=$HOME SECRET=${SECRET:-unset} "
                                + "JAVA_TOOL_OPTIONS=${JAVA_TOOL_OPTIONS:-unset}\""),
                tempDir,
                SandboxBattleRunner.scrubbedEnvironment(tempDir),
                Duration.ofSeconds(30),
                stdout, stderr, null);

        assertEquals(0, outcome.exitCode());
        String out = Files.readString(stdout);
        assertTrue(out.contains("HOME=" + tempDir), out);
        assertTrue(out.contains("SECRET=unset"), out);
        assertTrue(out.contains("JAVA_TOOL_OPTIONS=unset"), out);
    }
}
