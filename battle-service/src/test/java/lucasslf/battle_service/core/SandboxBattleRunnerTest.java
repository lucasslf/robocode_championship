package lucasslf.battle_service.core;

import lucasslf.battle_engine.BattleConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
 * Slice 5 adds sandbox UID/netns env parsing, isolation-chain
 * command construction, and probe-based plan resolution with a
 * fake probe. Seed secrecy: the seed never appears in argv or the
 * environment, is delivered on the child's stdin pipe, and the
 * supervisor's byte copy is zeroed.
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

        assertEquals(Duration.ofSeconds(25),
                SandboxBattleRunner.deadlinePerRoundFromEnv(Map.of()));
        assertEquals(Duration.ofSeconds(10),
                SandboxBattleRunner.deadlinePerRoundFromEnv(
                        Map.of("BATTLE_DEADLINE_PER_ROUND_SECONDS", "10")));
        assertEquals(Duration.ofSeconds(25),
                SandboxBattleRunner.deadlinePerRoundFromEnv(
                        Map.of("BATTLE_DEADLINE_PER_ROUND_SECONDS", "soon")));
        assertEquals(Duration.ofSeconds(25),
                SandboxBattleRunner.deadlinePerRoundFromEnv(
                        Map.of("BATTLE_DEADLINE_PER_ROUND_SECONDS", "0")));

        assertEquals("512m", SandboxBattleRunner.xmxFromEnv(Map.of()));
        assertEquals("1g", SandboxBattleRunner.xmxFromEnv(
                Map.of("BATTLE_SANDBOX_XMX", "1g")));
        // Flag-smuggling attempts fall back to the default.
        assertEquals("512m", SandboxBattleRunner.xmxFromEnv(
                Map.of("BATTLE_SANDBOX_XMX", "512m -Dfoo=bar")));
    }

    @Test
    void jvmFlagsEnvParsing() {
        assertEquals(List.of("-XX:TieredStopAtLevel=1"),
                SandboxBattleRunner.jvmFlagsFromEnv(Map.of()));
        assertEquals(List.of(), SandboxBattleRunner.jvmFlagsFromEnv(
                Map.of("BATTLE_SANDBOX_JVM_FLAGS", "off")));
        assertEquals(List.of("-XX:+UseSerialGC", "-Xss512k"),
                SandboxBattleRunner.jvmFlagsFromEnv(Map.of(
                        "BATTLE_SANDBOX_JVM_FLAGS",
                        "-XX:+UseSerialGC -Xss512k")));
        // Anything that changes what code runs (or disables
        // bytecode verification) falls back to the default.
        for (String bad : List.of("-jar /tmp/evil.jar", "-cp /tmp",
                "-javaagent:/tmp/a.jar", "-Dfoo=bar", "-Xverify:none",
                "TieredStopAtLevel=1")) {
            assertEquals(SandboxBattleRunner.DEFAULT_JVM_FLAGS,
                    SandboxBattleRunner.jvmFlagsFromEnv(
                            Map.of("BATTLE_SANDBOX_JVM_FLAGS", bad)),
                    bad);
        }
    }

    @Test
    void effectiveDeadlineScalesWithRounds() {
        Duration base = Duration.ofSeconds(180);
        Duration perRound = Duration.ofSeconds(25);
        // Access division: per-round term already above the base.
        assertEquals(Duration.ofSeconds(250),
                SandboxBattleRunner.effectiveDeadline(base, perRound, 10));
        // Main division regression: 35 rounds at ~9s/round observed
        // (~320s) must fit; the old flat 180s cap killed these.
        assertEquals(Duration.ofSeconds(875),
                SandboxBattleRunner.effectiveDeadline(base, perRound, 35));
        assertEquals(Duration.ofSeconds(1250),
                SandboxBattleRunner.effectiveDeadline(base, perRound, 50));
        // Base is a floor for short battles / startup overhead.
        assertEquals(base,
                SandboxBattleRunner.effectiveDeadline(base, perRound, 1));
        assertEquals(base,
                SandboxBattleRunner.effectiveDeadline(base, perRound, 0));
        // Env overrides compose the same way.
        assertEquals(Duration.ofSeconds(350),
                SandboxBattleRunner.effectiveDeadline(
                        Duration.ofSeconds(45), Duration.ofSeconds(10), 35));
        // prlimit CPU cap derives from the effective deadline.
        assertEquals(1780, SandboxBattleRunner.cpuLimitSeconds(
                SandboxBattleRunner.effectiveDeadline(base, perRound, 35)));
        assertEquals(390, SandboxBattleRunner.cpuLimitSeconds(base));
    }

    @Test
    void commandCarriesHeapCapAndConfigButNeverTheSeed(@TempDir Path tempDir) {
        UUID battleId = UUID.randomUUID();
        long seed = 424242424242L;
        BattleConfig config = BattleConfig.builder()
                .seed(seed).rounds(10).battlefieldWidth(800).battlefieldHeight(600)
                .build();
        List<String> command = SandboxBattleRunner.buildCommand(
                Path.of("/usr/bin/java"), "512m",
                SandboxBattleRunner.DEFAULT_JVM_FLAGS,
                Path.of("/battle-engine.jar"),
                tempDir, battleId,
                Path.of("robots/a.jar"), Path.of("robots/b.jar"),
                config, tempDir.resolve("recording.jsonl"));

        assertTrue(command.contains("-Xmx512m"), command.toString());
        assertTrue(command.contains("-XX:TieredStopAtLevel=1"),
                command.toString());
        // Tuning flags come before -jar, i.e. they are JVM flags,
        // not DemoBattle arguments.
        assertTrue(command.indexOf("-XX:TieredStopAtLevel=1")
                < command.indexOf("-jar"), command.toString());
        assertTrue(command.contains("-jar"), command.toString());
        assertTrue(command.contains("/battle-engine.jar"), command.toString());
        assertTrue(command.contains(battleId.toString()), command.toString());
        // The seed is secret: argv carries only --seed-stdin, never
        // --seed or the value (argv is robot-readable via
        // /proc/self/cmdline), and neither does the environment.
        assertTrue(command.contains("--seed-stdin"), command.toString());
        assertFalse(command.contains("--seed"), command.toString());
        assertTrue(command.stream()
                        .noneMatch(arg -> arg.contains(Long.toString(seed))),
                command.toString());
        assertTrue(SandboxBattleRunner.scrubbedEnvironment(tempDir).values()
                        .stream()
                        .noneMatch(value -> value.contains(Long.toString(seed))));
        assertTrue(command.contains("--rounds") && command.contains("10"),
                command.toString());
        assertTrue(command.contains("--recording"), command.toString());
        // Robot jars are absolutized: the sandbox cwd is the temp dir.
        assertTrue(command.stream().anyMatch(arg -> arg.endsWith("robots/a.jar")
                && Path.of(arg).isAbsolute()), command.toString());
    }

    @Test
    void sandboxUidAndNetnsEnvParsing() {
        assertEquals(10001, SandboxBattleRunner.sandboxUidFromEnv(Map.of()));
        assertEquals(12345, SandboxBattleRunner.sandboxUidFromEnv(
                Map.of("BATTLE_SANDBOX_UID", "12345")));
        assertNull(SandboxBattleRunner.sandboxUidFromEnv(
                Map.of("BATTLE_SANDBOX_UID", "off")));
        // Invalid values (incl. 0) fall back to the default UID,
        // never silently to no isolation.
        assertEquals(10001, SandboxBattleRunner.sandboxUidFromEnv(
                Map.of("BATTLE_SANDBOX_UID", "0")));
        assertEquals(10001, SandboxBattleRunner.sandboxUidFromEnv(
                Map.of("BATTLE_SANDBOX_UID", "sandbox;rm -rf")));

        assertEquals(SandboxBattleRunner.NetnsMode.AUTO,
                SandboxBattleRunner.netnsModeFromEnv(Map.of()));
        assertEquals(SandboxBattleRunner.NetnsMode.OFF,
                SandboxBattleRunner.netnsModeFromEnv(
                        Map.of("BATTLE_SANDBOX_NETNS", "off")));
        assertEquals(SandboxBattleRunner.NetnsMode.REQUIRED,
                SandboxBattleRunner.netnsModeFromEnv(
                        Map.of("BATTLE_SANDBOX_NETNS", "required")));
        assertEquals(SandboxBattleRunner.NetnsMode.AUTO,
                SandboxBattleRunner.netnsModeFromEnv(
                        Map.of("BATTLE_SANDBOX_NETNS", "sometimes")));
    }

    private static SandboxBattleRunner.IsolationPlan plan(
            Integer uid, SandboxBattleRunner.NetnsStrategy strategy,
            boolean prlimit) {
        return new SandboxBattleRunner.IsolationPlan(uid, strategy, prlimit,
                Path.of("/usr/bin/setpriv"), Path.of("/usr/bin/unshare"),
                Path.of("/usr/bin/prlimit"), "");
    }

    @Test
    void wrapCommandDropThenUserns() {
        List<String> wrapped = SandboxBattleRunner.wrapCommand(
                List.of("/usr/bin/java", "-jar", "/battle-engine.jar"),
                plan(10001, SandboxBattleRunner.NetnsStrategy.DROP_THEN_USERNS,
                        true),
                Duration.ofSeconds(180));
        assertEquals(List.of(
                "/usr/bin/setpriv", "--reuid=10001", "--regid=10001",
                "--clear-groups", "--no-new-privs", "--inh-caps=-all",
                "--ambient-caps=-all", "--bounding-set=-all",
                "/usr/bin/unshare", "--user", "--map-root-user", "--net",
                "/usr/bin/prlimit", "--cpu=390",
                "--fsize=" + SandboxBattleRunner.MAX_RECORDING_BYTES,
                "--nproc=1024", "--nofile=512", "--core=0",
                "/usr/bin/java", "-jar", "/battle-engine.jar"), wrapped);

        // Rounds-scaled deadline scales the prlimit CPU cap too:
        // 35 rounds -> 875s deadline -> 2*875+30 CPU seconds.
        List<String> mainWrapped = SandboxBattleRunner.wrapCommand(
                List.of("java"),
                plan(10001, SandboxBattleRunner.NetnsStrategy.NONE, true),
                SandboxBattleRunner.effectiveDeadline(
                        Duration.ofSeconds(180), Duration.ofSeconds(25), 35));
        assertTrue(mainWrapped.contains("--cpu=1780"),
                mainWrapped.toString());
    }

    @Test
    void wrapCommandNetnsThenDropAndDropOnlyAndPlain() {
        List<String> netnsThenDrop = SandboxBattleRunner.wrapCommand(
                List.of("java"),
                plan(10001, SandboxBattleRunner.NetnsStrategy.NETNS_THEN_DROP,
                        false),
                Duration.ofSeconds(180));
        assertEquals("/usr/bin/unshare", netnsThenDrop.get(0));
        assertEquals("--net", netnsThenDrop.get(1));
        assertEquals("/usr/bin/setpriv", netnsThenDrop.get(2));
        assertTrue(netnsThenDrop.contains("--reuid=10001"));
        assertFalse(netnsThenDrop.contains("/usr/bin/prlimit"));

        List<String> dropOnly = SandboxBattleRunner.wrapCommand(
                List.of("java"),
                plan(10001, SandboxBattleRunner.NetnsStrategy.NONE, false),
                Duration.ofSeconds(180));
        assertEquals("/usr/bin/setpriv", dropOnly.get(0));
        assertFalse(dropOnly.contains("/usr/bin/unshare"));

        // No drop, no netns, no prlimit: command untouched.
        assertEquals(List.of("java"), SandboxBattleRunner.wrapCommand(
                List.of("java"),
                plan(null, SandboxBattleRunner.NetnsStrategy.NONE, false),
                Duration.ofSeconds(180)));
    }

    @Test
    void resolvePicksFirstVerifiedNetnsStrategy() {
        // DROP_THEN_USERNS probe fails (e.g. Docker blocks
        // unprivileged user namespaces), NETNS_THEN_DROP verifies.
        var resolved = SandboxBattleRunner.resolveIsolation(
                10001, SandboxBattleRunner.NetnsMode.AUTO,
                Duration.ofSeconds(180), 0,
                Path.of("/usr/bin/setpriv"), Path.of("/usr/bin/unshare"),
                Path.of("/usr/bin/prlimit"), "net:[1]",
                command -> command.contains("--map-root-user")
                        ? SandboxBattleRunner.ProbeResult.failed()
                        : new SandboxBattleRunner.ProbeResult(
                                true, 10001, "net:[2]"));
        assertEquals(SandboxBattleRunner.NetnsStrategy.NETNS_THEN_DROP,
                resolved.netnsStrategy());
        assertEquals(10001, resolved.sandboxUid());
        assertTrue(resolved.netns());
        assertTrue(resolved.summary().contains("uid=10001"),
                resolved.summary());
        assertTrue(resolved.summary().contains("netns=on"),
                resolved.summary());
    }

    @Test
    void resolveNeverClaimsUnverifiedNetns() {
        // Probe "succeeds" but reports the supervisor's own netns:
        // not isolated, must not be claimed. Falls back to
        // drop-only with a loud warning in the summary.
        var resolved = SandboxBattleRunner.resolveIsolation(
                10001, SandboxBattleRunner.NetnsMode.AUTO,
                Duration.ofSeconds(180), 0,
                Path.of("/usr/bin/setpriv"), Path.of("/usr/bin/unshare"),
                null, "net:[1]",
                command -> new SandboxBattleRunner.ProbeResult(
                        true, command.contains("--map-root-user") ? 0 : 10001,
                        "net:[1]"));
        assertEquals(SandboxBattleRunner.NetnsStrategy.NONE,
                resolved.netnsStrategy());
        assertFalse(resolved.netns());
        assertEquals(10001, resolved.sandboxUid());
        assertTrue(resolved.summary().contains("netns=off"),
                resolved.summary());
        assertTrue(resolved.summary().contains("WARNING"),
                resolved.summary());
    }

    @Test
    void resolveNonRootSupervisorCannotDropUid() {
        var resolved = SandboxBattleRunner.resolveIsolation(
                10001, SandboxBattleRunner.NetnsMode.AUTO,
                Duration.ofSeconds(180), 1000,
                Path.of("/usr/bin/setpriv"), Path.of("/usr/bin/unshare"),
                null, "net:[1]",
                command -> new SandboxBattleRunner.ProbeResult(
                        true, command.contains("--map-root-user") ? 0 : 1000,
                        "net:[2]"));
        assertNull(resolved.sandboxUid());
        assertEquals(SandboxBattleRunner.NetnsStrategy.USERNS_NO_DROP,
                resolved.netnsStrategy());
        assertTrue(resolved.summary().contains("NOT dropped"),
                resolved.summary());
        assertTrue(resolved.summary().contains("not root"),
                resolved.summary());
    }

    @Test
    void resolveRequiredNetnsFailureIsVisibleInPlan() {
        var resolved = SandboxBattleRunner.resolveIsolation(
                10001, SandboxBattleRunner.NetnsMode.REQUIRED,
                Duration.ofSeconds(180), 0,
                Path.of("/usr/bin/setpriv"), Path.of("/usr/bin/unshare"),
                null, "net:[1]",
                command -> command.contains("/usr/bin/unshare")
                        ? SandboxBattleRunner.ProbeResult.failed()
                        : new SandboxBattleRunner.ProbeResult(
                                true, 10001, "net:[1]"));
        // run() turns this plan + REQUIRED into a failed battle.
        assertFalse(resolved.netns());
        assertTrue(resolved.summary().contains("required"),
                resolved.summary());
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
                stdout, stderr, null, null);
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
                stdout, stderr, null, null);

        assertEquals(0, outcome.exitCode());
        String out = Files.readString(stdout);
        assertTrue(out.contains("HOME=" + tempDir), out);
        assertTrue(out.contains("SECRET=unset"), out);
        assertTrue(out.contains("JAVA_TOOL_OPTIONS=unset"), out);
    }

    @Test
    void executeDeliversSeedLineOnStdinAndZeroesIt(@TempDir Path tempDir)
            throws Exception {
        Path stdout = tempDir.resolve("stdout.log");
        Path stderr = tempDir.resolve("stderr.log");
        byte[] seedLine = "424242424242\n".getBytes(StandardCharsets.UTF_8);
        // The child reads one line, then must see EOF on stdin
        // (the pipe is closed after the seed line): cat would hang
        // to the deadline if the pipe stayed open.
        SandboxBattleRunner.ProcessOutcome outcome = SandboxBattleRunner.execute(
                List.of("/bin/sh", "-c",
                        "IFS= read -r line; printf '%s' \"$line\"; "
                                + "if IFS= read -r extra; then printf EXTRA; "
                                + "else printf EOF; fi"),
                tempDir,
                SandboxBattleRunner.scrubbedEnvironment(tempDir),
                Duration.ofSeconds(30),
                stdout, stderr, null, seedLine);

        assertEquals(0, outcome.exitCode());
        assertEquals("424242424242EOF", Files.readString(stdout));
        for (byte b : seedLine) {
            assertEquals(0, b, "seed line bytes must be zeroed after delivery");
        }
    }

    @Test
    void executeZeroesSeedLineWhenProcessFailsToStart(@TempDir Path tempDir) {
        byte[] seedLine = "424242424242\n".getBytes(StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> SandboxBattleRunner.execute(
                List.of("/no/such/binary"),
                tempDir,
                SandboxBattleRunner.scrubbedEnvironment(tempDir),
                Duration.ofSeconds(30),
                tempDir.resolve("stdout.log"), tempDir.resolve("stderr.log"),
                null, seedLine));
        for (byte b : seedLine) {
            assertEquals(0, b, "seed line bytes must be zeroed on start failure");
        }
    }

    /** Forfeit attribution from stderr / trailing robot_error. */
    @Test
    void faultAttributionFromEvidence(@TempDir Path tempDir) throws Exception {
        List<String> participants = List.of("test.A", "test.B");
        Path stderr = tempDir.resolve("stderr.log");
        Path recording = tempDir.resolve("recording.jsonl");

        Files.writeString(stderr,
                "battle failed: java.io.IOException: cannot instantiate "
                        + "robot test.B from /robots/test.B_1.0.jar");
        Files.writeString(recording, "{\"type\":\"battle_started\"}\n");
        assertEquals(1, SandboxBattleRunner.faultRobotIndex(
                stderr, recording, participants));

        Files.writeString(stderr, "some unrelated crash");
        Files.writeString(recording,
                "{\"type\":\"turn\"}\n"
                        + "{\"type\":\"robot_error\",\"robot\":\"test.A\","
                        + "\"error\":\"boom\"}\n");
        assertEquals(0, SandboxBattleRunner.faultRobotIndex(
                stderr, recording, participants));

        Files.writeString(recording, "{\"type\":\"turn\"}\n");
        assertEquals(-1, SandboxBattleRunner.faultRobotIndex(
                stderr, recording, participants));
        BattleFailureException failure =
                SandboxBattleRunner.afterStartFailure(
                        "timeout", "timed out", stderr, recording,
                        participants);
        assertEquals(BattleFailureException.Kind.UNATTRIBUTABLE_AFTER_START,
                failure.kind());
    }

    /** Issue #87: same-classname jars get distinct identities. */
    @Test
    void sameClassnameParticipantsDisambiguated(@TempDir Path tempDir)
            throws Exception {
        Path jar1 = tempDir.resolve("mirror1.jar");
        Path jar2 = tempDir.resolve("mirror2.jar");
        for (Path jarPath : List.of(jar1, jar2)) {
            try (java.util.jar.JarOutputStream jar =
                         new java.util.jar.JarOutputStream(
                                 Files.newOutputStream(jarPath))) {
                jar.putNextEntry(new java.util.jar.JarEntry(
                        "test/Mirror.properties"));
                jar.write("robot.classname=test.Mirror\n"
                        .getBytes(StandardCharsets.UTF_8));
                jar.closeEntry();
            }
        }
        assertEquals(List.of("test.Mirror#1", "test.Mirror#2"),
                SandboxBattleRunner.expectedParticipants(jar1, jar2));
    }

    /** An unloadable jar forfeits its robot, not the battle. */
    @Test
    void unloadableJarIsRobotFault(@TempDir Path tempDir) throws Exception {
        Path badJar = tempDir.resolve("bad.jar");
        Files.writeString(badJar, "not a jar");
        Path goodJar = tempDir.resolve("good.jar");
        try (java.util.jar.JarOutputStream jar =
                     new java.util.jar.JarOutputStream(
                             Files.newOutputStream(goodJar))) {
            jar.putNextEntry(new java.util.jar.JarEntry("test/B.properties"));
            jar.write("robot.classname=test.B\n"
                    .getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
        BattleFailureException failure = assertThrows(
                BattleFailureException.class,
                () -> SandboxBattleRunner.expectedParticipants(badJar, goodJar));
        assertEquals(BattleFailureException.Kind.ROBOT_FAULT, failure.kind());
        assertEquals(0, failure.faultRobotIndex());
        assertEquals("unloadable_jar", failure.reason());
    }
}
