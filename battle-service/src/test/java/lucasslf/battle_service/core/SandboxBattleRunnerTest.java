package lucasslf.battle_service.core;

import lucasslf.battle_engine.BattleConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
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
 * fake probe. Issue #85 adds the per-battle UID lease pool,
 * process-group descendant kill (forking process), per-battle
 * disk quota, and seccomp/tmpfs detection. Seed secrecy: the
 * seed never appears in argv or the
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
                SandboxConfig.deadlineFromEnv(Map.of()));
        assertEquals(Duration.ofSeconds(45), SandboxConfig.deadlineFromEnv(
                Map.of("BATTLE_DEADLINE_SECONDS", "45")));
        assertEquals(Duration.ofSeconds(180), SandboxConfig.deadlineFromEnv(
                Map.of("BATTLE_DEADLINE_SECONDS", "soon")));
        assertEquals(Duration.ofSeconds(180), SandboxConfig.deadlineFromEnv(
                Map.of("BATTLE_DEADLINE_SECONDS", "-5")));

        assertEquals(Duration.ofSeconds(25),
                SandboxConfig.deadlinePerRoundFromEnv(Map.of()));
        assertEquals(Duration.ofSeconds(10),
                SandboxConfig.deadlinePerRoundFromEnv(
                        Map.of("BATTLE_DEADLINE_PER_ROUND_SECONDS", "10")));
        assertEquals(Duration.ofSeconds(25),
                SandboxConfig.deadlinePerRoundFromEnv(
                        Map.of("BATTLE_DEADLINE_PER_ROUND_SECONDS", "soon")));
        assertEquals(Duration.ofSeconds(25),
                SandboxConfig.deadlinePerRoundFromEnv(
                        Map.of("BATTLE_DEADLINE_PER_ROUND_SECONDS", "0")));

        assertEquals("512m", SandboxConfig.xmxFromEnv(Map.of()));
        assertEquals("1g", SandboxConfig.xmxFromEnv(
                Map.of("BATTLE_SANDBOX_XMX", "1g")));
        // Flag-smuggling attempts fall back to the default.
        assertEquals("512m", SandboxConfig.xmxFromEnv(
                Map.of("BATTLE_SANDBOX_XMX", "512m -Dfoo=bar")));
    }

    @Test
    void jvmFlagsEnvParsing() {
        assertEquals(List.of("-XX:TieredStopAtLevel=1"),
                SandboxConfig.jvmFlagsFromEnv(Map.of()));
        assertEquals(List.of(), SandboxConfig.jvmFlagsFromEnv(
                Map.of("BATTLE_SANDBOX_JVM_FLAGS", "off")));
        assertEquals(List.of("-XX:+UseSerialGC", "-Xss512k"),
                SandboxConfig.jvmFlagsFromEnv(Map.of(
                        "BATTLE_SANDBOX_JVM_FLAGS",
                        "-XX:+UseSerialGC -Xss512k")));
        // Anything that changes what code runs (or disables
        // bytecode verification) falls back to the default.
        for (String bad : List.of("-jar /tmp/evil.jar", "-cp /tmp",
                "-javaagent:/tmp/a.jar", "-Dfoo=bar", "-Xverify:none",
                "TieredStopAtLevel=1")) {
            assertEquals(SandboxConfig.DEFAULT_JVM_FLAGS,
                    SandboxConfig.jvmFlagsFromEnv(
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
                SandboxConfig.effectiveDeadline(base, perRound, 10));
        // Main division regression: 35 rounds at ~9s/round observed
        // (~320s) must fit; the old flat 180s cap killed these.
        assertEquals(Duration.ofSeconds(875),
                SandboxConfig.effectiveDeadline(base, perRound, 35));
        assertEquals(Duration.ofSeconds(1250),
                SandboxConfig.effectiveDeadline(base, perRound, 50));
        // Base is a floor for short battles / startup overhead.
        assertEquals(base,
                SandboxConfig.effectiveDeadline(base, perRound, 1));
        assertEquals(base,
                SandboxConfig.effectiveDeadline(base, perRound, 0));
        // Env overrides compose the same way.
        assertEquals(Duration.ofSeconds(350),
                SandboxConfig.effectiveDeadline(
                        Duration.ofSeconds(45), Duration.ofSeconds(10), 35));
        // prlimit CPU cap derives from the effective deadline.
        assertEquals(1780, SandboxConfig.cpuLimitSeconds(
                SandboxConfig.effectiveDeadline(base, perRound, 35)));
        assertEquals(390, SandboxConfig.cpuLimitSeconds(base));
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
                SandboxConfig.DEFAULT_JVM_FLAGS,
                Path.of("/battle-engine.jar"),
                tempDir, battleId,
                Path.of("robots/a.jar"), Path.of("robots/b.jar"),
                config, tempDir.resolve("recording.jsonl"));

        assertTrue(command.contains("-Xmx512m"), command.toString());
        assertTrue(command.contains("-XX:TieredStopAtLevel=1"),
                command.toString());
        // Non-heap memory caps (#156) are hardcoded like the
        // security properties, not tuning flags.
        for (String cap : List.of("-XX:MaxMetaspaceSize=128m",
                "-XX:MaxDirectMemorySize=64m",
                "-XX:ReservedCodeCacheSize=64m", "-Xss1m")) {
            assertTrue(command.contains(cap), command.toString());
            assertTrue(command.indexOf(cap) < command.indexOf("-jar"),
                    command.toString());
        }
        // Security properties (#148) are hardcoded, not tuning
        // flags: common-pool parallelism 1 and headless AWT.
        assertTrue(command.contains(
                        "-Djava.util.concurrent.ForkJoinPool"
                                + ".common.parallelism=1"),
                command.toString());
        assertTrue(command.contains("-Djava.awt.headless=true"),
                command.toString());
        assertTrue(command.indexOf("-Djava.awt.headless=true")
                < command.indexOf("-jar"), command.toString());
        // ... and BATTLE_SANDBOX_JVM_FLAGS=off (empty tuning list)
        // cannot remove them.
        List<String> noTuning = SandboxBattleRunner.buildCommand(
                Path.of("/usr/bin/java"), "512m", List.of(),
                Path.of("/battle-engine.jar"),
                tempDir, battleId,
                Path.of("robots/a.jar"), Path.of("robots/b.jar"),
                config, null);
        assertTrue(noTuning.contains(
                        "-Djava.util.concurrent.ForkJoinPool"
                                + ".common.parallelism=1"),
                noTuning.toString());
        assertTrue(noTuning.contains("-Djava.awt.headless=true"),
                noTuning.toString());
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
        assertEquals(10001, SandboxConfig.sandboxUidFromEnv(Map.of()));
        assertEquals(12345, SandboxConfig.sandboxUidFromEnv(
                Map.of("BATTLE_SANDBOX_UID", "12345")));
        assertNull(SandboxConfig.sandboxUidFromEnv(
                Map.of("BATTLE_SANDBOX_UID", "off")));
        // Invalid values (incl. 0) fall back to the default UID,
        // never silently to no isolation.
        assertEquals(10001, SandboxConfig.sandboxUidFromEnv(
                Map.of("BATTLE_SANDBOX_UID", "0")));
        assertEquals(10001, SandboxConfig.sandboxUidFromEnv(
                Map.of("BATTLE_SANDBOX_UID", "sandbox;rm -rf")));
        // Pool base beyond the safe range falls back too.
        assertEquals(10001, SandboxConfig.sandboxUidFromEnv(
                Map.of("BATTLE_SANDBOX_UID", "65534")));

        assertEquals(64, SandboxConfig.sandboxUidCountFromEnv(Map.of()));
        assertEquals(8, SandboxConfig.sandboxUidCountFromEnv(
                Map.of("BATTLE_SANDBOX_UID_COUNT", "8")));
        assertEquals(64, SandboxConfig.sandboxUidCountFromEnv(
                Map.of("BATTLE_SANDBOX_UID_COUNT", "0")));
        assertEquals(64, SandboxConfig.sandboxUidCountFromEnv(
                Map.of("BATTLE_SANDBOX_UID_COUNT", "99999")));
        // Range clamps at MAX_SANDBOX_UID.
        assertEquals(2, SandboxConfig.effectiveSandboxUidCount(
                59999, 64));
        assertEquals(0, SandboxConfig.effectiveSandboxUidCount(
                null, 64));

        assertEquals(SandboxConfig.IsolationMode.AUTO,
                SandboxConfig.isolationModeFromEnv(Map.of()));
        assertEquals(SandboxConfig.IsolationMode.REQUIRED,
                SandboxConfig.isolationModeFromEnv(
                        Map.of("BATTLE_SANDBOX_ISOLATION", "required")));
        assertEquals(SandboxConfig.IsolationMode.AUTO,
                SandboxConfig.isolationModeFromEnv(
                        Map.of("BATTLE_SANDBOX_ISOLATION", "off")));

        assertEquals(SandboxConfig.NetnsMode.AUTO,
                SandboxConfig.netnsModeFromEnv(Map.of()));
        assertEquals(SandboxConfig.NetnsMode.OFF,
                SandboxConfig.netnsModeFromEnv(
                        Map.of("BATTLE_SANDBOX_NETNS", "off")));
        assertEquals(SandboxConfig.NetnsMode.REQUIRED,
                SandboxConfig.netnsModeFromEnv(
                        Map.of("BATTLE_SANDBOX_NETNS", "required")));
        assertEquals(SandboxConfig.NetnsMode.AUTO,
                SandboxConfig.netnsModeFromEnv(
                        Map.of("BATTLE_SANDBOX_NETNS", "sometimes")));
    }

    private static SandboxBattleRunner.IsolationPlan plan(
            Integer uid, SandboxBattleRunner.NetnsStrategy strategy,
            boolean prlimit) {
        return plan(uid, strategy, prlimit, false);
    }

    private static SandboxBattleRunner.IsolationPlan plan(
            Integer uid, SandboxBattleRunner.NetnsStrategy strategy,
            boolean prlimit, boolean processGroup) {
        return new SandboxBattleRunner.IsolationPlan(uid, 64, strategy,
                prlimit, processGroup, true, true,
                new SandboxBattleRunner.DiskQuota(
                        true, 1024L * 1024 * 1024, Path.of("/tmp")),
                Path.of("/usr/bin/setpriv"), Path.of("/usr/bin/unshare"),
                Path.of("/usr/bin/prlimit"), Path.of("/usr/bin/setsid"),
                "", List.of());
    }

    private static SandboxBattleRunner.ProbeResult probeOk(
            int uid, String netns) {
        return new SandboxBattleRunner.ProbeResult(true, uid, netns, true);
    }

    @Test
    void wrapCommandDropThenUserns() {
        // Leased UID (10007, not the pool base) is what setpriv
        // drops to; setsid is outermost for descendant kill.
        List<String> wrapped = SandboxBattleRunner.wrapCommand(
                List.of("/usr/bin/java", "-jar", "/battle-engine.jar"),
                plan(10001, SandboxBattleRunner.NetnsStrategy.DROP_THEN_USERNS,
                        true, true),
                Duration.ofSeconds(180), 10007);
        assertEquals(List.of(
                "/usr/bin/setsid",
                "/usr/bin/setpriv", "--reuid=10007", "--regid=10007",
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
                SandboxConfig.effectiveDeadline(
                        Duration.ofSeconds(180), Duration.ofSeconds(25), 35),
                10001);
        assertTrue(mainWrapped.contains("--cpu=1780"),
                mainWrapped.toString());
    }

    @Test
    void wrapCommandNetnsThenDropAndDropOnlyAndPlain() {
        List<String> netnsThenDrop = SandboxBattleRunner.wrapCommand(
                List.of("java"),
                plan(10001, SandboxBattleRunner.NetnsStrategy.NETNS_THEN_DROP,
                        false),
                Duration.ofSeconds(180), 10002);
        assertEquals("/usr/bin/unshare", netnsThenDrop.get(0));
        assertEquals("--net", netnsThenDrop.get(1));
        assertEquals("/usr/bin/setpriv", netnsThenDrop.get(2));
        assertTrue(netnsThenDrop.contains("--reuid=10002"));
        assertFalse(netnsThenDrop.contains("/usr/bin/prlimit"));
        assertFalse(netnsThenDrop.contains("/usr/bin/setsid"));

        List<String> dropOnly = SandboxBattleRunner.wrapCommand(
                List.of("java"),
                plan(10001, SandboxBattleRunner.NetnsStrategy.NONE, false),
                Duration.ofSeconds(180), 10003);
        assertEquals("/usr/bin/setpriv", dropOnly.get(0));
        assertTrue(dropOnly.contains("--reuid=10003"));
        assertFalse(dropOnly.contains("/usr/bin/unshare"));

        // No drop, no netns, no prlimit, no group: untouched.
        assertEquals(List.of("java"), SandboxBattleRunner.wrapCommand(
                List.of("java"),
                plan(null, SandboxBattleRunner.NetnsStrategy.NONE, false),
                Duration.ofSeconds(180), null));
    }

    private static SandboxBattleRunner.DiskQuota tmpfsQuota() {
        return new SandboxBattleRunner.DiskQuota(
                true, 1024L * 1024 * 1024, Path.of("/tmp"));
    }

    @Test
    void resolvePicksFirstVerifiedNetnsStrategy() {
        // DROP_THEN_USERNS probe fails (e.g. Docker blocks
        // unprivileged user namespaces), NETNS_THEN_DROP verifies.
        var resolved = SandboxBattleRunner.resolveIsolation(
                10001, 64, SandboxConfig.NetnsMode.AUTO,
                Duration.ofSeconds(180), 0,
                Path.of("/usr/bin/setpriv"), Path.of("/usr/bin/unshare"),
                Path.of("/usr/bin/prlimit"), Path.of("/usr/bin/setsid"),
                "net:[1]", true, true, tmpfsQuota(),
                command -> command.contains("--map-root-user")
                        ? SandboxBattleRunner.ProbeResult.failed()
                        : probeOk(10001, "net:[2]"));
        assertEquals(SandboxBattleRunner.NetnsStrategy.NETNS_THEN_DROP,
                resolved.netnsStrategy());
        assertEquals(10001, resolved.sandboxUidBase());
        assertEquals(64, resolved.sandboxUidCount());
        assertTrue(resolved.netns());
        assertTrue(resolved.processGroup());
        assertTrue(resolved.missingRequiredControls().isEmpty(),
                resolved.summary());
        assertTrue(resolved.summary().contains("uid=10001-10064"),
                resolved.summary());
        assertTrue(resolved.summary().contains("netns=on"),
                resolved.summary());
        assertTrue(resolved.summary().contains("process-group=on"),
                resolved.summary());
        assertTrue(resolved.summary().contains("seccomp=custom-profile"),
                resolved.summary());
        assertTrue(resolved.summary().contains("tmpfs-cap-1024MiB"),
                resolved.summary());
        assertTrue(resolved.summary().contains("required-controls=ok"),
                resolved.summary());
    }

    @Test
    void resolveNeverClaimsUnverifiedNetns() {
        // Probe "succeeds" but reports the supervisor's own netns:
        // not isolated, must not be claimed. Falls back to
        // drop-only with a loud warning in the summary.
        var resolved = SandboxBattleRunner.resolveIsolation(
                10001, 64, SandboxConfig.NetnsMode.AUTO,
                Duration.ofSeconds(180), 0,
                Path.of("/usr/bin/setpriv"), Path.of("/usr/bin/unshare"),
                null, Path.of("/usr/bin/setsid"), "net:[1]",
                true, true, tmpfsQuota(),
                command -> probeOk(
                        command.contains("--map-root-user") ? 0 : 10001,
                        "net:[1]"));
        assertEquals(SandboxBattleRunner.NetnsStrategy.NONE,
                resolved.netnsStrategy());
        assertFalse(resolved.netns());
        assertEquals(10001, resolved.sandboxUidBase());
        assertTrue(resolved.summary().contains("netns=off"),
                resolved.summary());
        assertTrue(resolved.summary().contains("WARNING"),
                resolved.summary());
        // No prlimit executable: required controls must say so.
        assertTrue(resolved.missingRequiredControls()
                        .contains("prlimit caps"),
                resolved.summary());
    }

    @Test
    void resolveNonRootSupervisorCannotDropUid() {
        var resolved = SandboxBattleRunner.resolveIsolation(
                10001, 64, SandboxConfig.NetnsMode.AUTO,
                Duration.ofSeconds(180), 1000,
                Path.of("/usr/bin/setpriv"), Path.of("/usr/bin/unshare"),
                null, null, "net:[1]", false, false,
                SandboxBattleRunner.DiskQuota.none(),
                command -> probeOk(
                        command.contains("--map-root-user") ? 0 : 1000,
                        "net:[2]"));
        assertNull(resolved.sandboxUidBase());
        assertEquals(SandboxBattleRunner.NetnsStrategy.USERNS_NO_DROP,
                resolved.netnsStrategy());
        assertTrue(resolved.summary().contains("NOT dropped"),
                resolved.summary());
        assertTrue(resolved.summary().contains("not root"),
                resolved.summary());
        // Every required control missing on this platform:
        // required isolation would fail startup/battles closed.
        assertTrue(resolved.missingRequiredControls()
                        .contains("per-battle UID lease pool"),
                resolved.summary());
        assertTrue(resolved.missingRequiredControls()
                        .contains("process-group descendant kill"),
                resolved.summary());
        assertTrue(resolved.missingRequiredControls()
                        .contains("tmpfs disk cap"),
                resolved.summary());
        assertTrue(resolved.missingRequiredControls()
                        .contains("custom seccomp profile"),
                resolved.summary());
        assertTrue(resolved.summary().contains("required-controls=MISSING"),
                resolved.summary());
    }

    @Test
    void resolveSingleUidPoolMissesRequiredControl() {
        var resolved = SandboxBattleRunner.resolveIsolation(
                10001, 1, SandboxConfig.NetnsMode.OFF,
                Duration.ofSeconds(180), 0,
                Path.of("/usr/bin/setpriv"), Path.of("/usr/bin/unshare"),
                Path.of("/usr/bin/prlimit"), Path.of("/usr/bin/setsid"),
                "net:[1]", true, true, tmpfsQuota(),
                command -> probeOk(10001, "net:[1]"));
        assertEquals(1, resolved.sandboxUidCount());
        assertTrue(resolved.missingRequiredControls()
                        .contains("per-battle UID lease pool"),
                resolved.summary());
        assertTrue(resolved.summary().contains("single shared UID"),
                resolved.summary());
    }

    @Test
    void resolveRequiredNetnsFailureIsVisibleInPlan() {
        var resolved = SandboxBattleRunner.resolveIsolation(
                10001, 64, SandboxConfig.NetnsMode.REQUIRED,
                Duration.ofSeconds(180), 0,
                Path.of("/usr/bin/setpriv"), Path.of("/usr/bin/unshare"),
                null, null, "net:[1]", true, true, tmpfsQuota(),
                command -> command.contains("/usr/bin/unshare")
                        ? SandboxBattleRunner.ProbeResult.failed()
                        : probeOk(10001, "net:[1]"));
        // run() turns this plan + REQUIRED into a failed battle.
        assertFalse(resolved.netns());
        assertTrue(resolved.summary().contains("required"),
                resolved.summary());
    }

    @Test
    void uidPoolLeasesDistinctUidsAndReusesAfterRelease()
            throws Exception {
        SandboxBattleRunner.UidPool pool =
                new SandboxBattleRunner.UidPool(20001, 2);
        SandboxBattleRunner.UidLease first = pool.lease();
        SandboxBattleRunner.UidLease second = pool.lease();
        assertNotEquals(first.uid, second.uid);
        assertEquals(2, pool.leasedCount());
        first.close();
        assertEquals(1, pool.leasedCount());
        // Released UID is reusable; double-close is harmless.
        first.close();
        SandboxBattleRunner.UidLease third = pool.lease();
        assertEquals(first.uid, third.uid);
        second.close();
        third.close();
        assertEquals(0, pool.leasedCount());
    }

    @Test
    void seccompAndDiskQuotaParsing() {
        assertTrue(SandboxBattleRunner.parseSeccompFilter(
                "Name:\tjava\nSeccomp:\t2\nSeccomp_filters:\t1\n"));
        assertFalse(SandboxBattleRunner.parseSeccompFilter(
                "Name:\tjava\nSeccomp:\t0\n"));
        assertFalse(SandboxBattleRunner.parseSeccompFilter("Name:\tjava\n"));

        String mounts = "overlay / overlay rw 0 0\n"
                + "tmpfs /tmp tmpfs rw,noexec,nosuid,nodev,size=1048576k 0 0\n"
                + "tmpfs /dev/shm tmpfs rw,nosuid,nodev 0 0\n";
        var quota = SandboxBattleRunner.parseDiskQuota(
                mounts, Path.of("/tmp"), 1024L * 1024 * 1024);
        assertTrue(quota.capped());
        assertEquals(1024L * 1024 * 1024, quota.capBytes());
        // Longest mount prefix wins: /var/tmp is on overlay here.
        var uncapped = SandboxBattleRunner.parseDiskQuota(
                mounts, Path.of("/var/tmp"), 500L * 1024 * 1024 * 1024);
        assertFalse(uncapped.capped());

        assertEquals(4242L, SandboxBattleRunner.parseProcStatPgid(
                "123 (java) S 1 4242 4242 0 -1 4194304"));
        // comm containing spaces and parens.
        assertEquals(4242L, SandboxBattleRunner.parseProcStatPgid(
                "123 (my (robot) proc) S 1 4242 4242 0 -1 4194304"));
        assertNull(SandboxBattleRunner.parseProcStatPgid("garbage"));
    }

    @Test
    void resolveFilterWithoutCustomProfileMissesRequiredControl() {
        // A seccomp filter is attached but the probe did not verify
        // the custom profile (e.g. compose security_opt dropped and
        // Docker's default profile is in effect): required
        // isolation must fail closed, never claim the custom
        // profile from Seccomp: 2 alone.
        var resolved = SandboxBattleRunner.resolveIsolation(
                10001, 64, SandboxConfig.NetnsMode.OFF,
                Duration.ofSeconds(180), 0,
                Path.of("/usr/bin/setpriv"), Path.of("/usr/bin/unshare"),
                Path.of("/usr/bin/prlimit"), Path.of("/usr/bin/setsid"),
                "net:[1]", true, false, tmpfsQuota(),
                command -> probeOk(10001, "net:[1]"));
        assertTrue(resolved.seccompFilter());
        assertFalse(resolved.customSeccompProfile());
        assertTrue(resolved.missingRequiredControls()
                        .contains("custom seccomp profile"),
                resolved.summary());
        assertTrue(resolved.summary().contains(
                        "custom profile NOT verified"),
                resolved.summary());
    }

    @Test
    void seccompProbeEnvAndMissingHelper() {
        assertEquals(Path.of("/usr/local/bin/seccomp-probe"),
                SandboxConfig.seccompProbeFromEnv(Map.of()));
        assertNull(SandboxConfig.seccompProbeFromEnv(
                Map.of("BATTLE_SANDBOX_SECCOMP_PROBE", "off")));
        assertEquals(Path.of("/opt/probe"),
                SandboxConfig.seccompProbeFromEnv(
                        Map.of("BATTLE_SANDBOX_SECCOMP_PROBE",
                                "/opt/probe")));
        // Missing/disabled helper never verifies.
        assertFalse(SandboxBattleRunner
                .customSeccompProfileVerified(null));
        assertFalse(SandboxBattleRunner.customSeccompProfileVerified(
                Path.of("/nonexistent/seccomp-probe")));
    }

    @Test
    void copyJarIntoSandboxIsPrivateReadOnly(@TempDir Path tempDir)
            throws Exception {
        Path source = tempDir.resolve("source.jar");
        Files.writeString(source, "jar-bytes");
        Path sandboxDir = Files.createDirectory(tempDir.resolve("battle"));
        Path copy = SandboxBattleRunner.copyJarIntoSandbox(
                source, sandboxDir, "robot1.jar", null);
        assertEquals("jar-bytes", Files.readString(copy));
        assertEquals(java.util.Set.of(PosixFilePermission.OWNER_READ),
                Files.getPosixFilePermissions(copy));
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

    private static void assertProcessDead(long pid) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            var handle = ProcessHandle.of(pid);
            if (handle.isEmpty()
                    || !SandboxBattleRunner.isProcessAlive(handle.get())) {
                return;
            }
            Thread.sleep(50);
        }
        fail("descendant process " + pid + " still alive");
    }

    @Test
    void executeKillsForkedDescendantsAtDeadline(@TempDir Path tempDir)
            throws Exception {
        // Forking robot shape: the sandbox process spawns a child
        // that outlives a plain destroy() of the parent. With
        // setsid + process-group kill both must die at deadline.
        Path stdout = tempDir.resolve("stdout.log");
        Path stderr = tempDir.resolve("stderr.log");
        Path childPidFile = tempDir.resolve("child.pid");
        SandboxBattleRunner.ProcessOutcome outcome = SandboxBattleRunner.execute(
                List.of("/usr/bin/setsid", "/bin/sh", "-c",
                        "sleep 30 & echo $! > " + childPidFile + "; sleep 30"),
                tempDir,
                SandboxBattleRunner.scrubbedEnvironment(tempDir),
                Duration.ofMillis(750),
                stdout, stderr, null, null,
                true, null, SandboxBattleRunner.MAX_BATTLE_DISK_BYTES);

        assertTrue(outcome.timedOut());
        long childPid = Long.parseLong(
                Files.readString(childPidFile).trim());
        assertProcessDead(childPid);
    }

    @Test
    void executeReapsDescendantsLeftAfterNormalExit(@TempDir Path tempDir)
            throws Exception {
        // Root exits immediately, daemon child remains: execute
        // must reap it before returning (UID lease release).
        Path stdout = tempDir.resolve("stdout.log");
        Path stderr = tempDir.resolve("stderr.log");
        Path childPidFile = tempDir.resolve("child.pid");
        SandboxBattleRunner.ProcessOutcome outcome = SandboxBattleRunner.execute(
                List.of("/usr/bin/setsid", "/bin/sh", "-c",
                        "sleep 30 & echo $! > " + childPidFile),
                tempDir,
                SandboxBattleRunner.scrubbedEnvironment(tempDir),
                Duration.ofSeconds(30),
                stdout, stderr, null, null,
                true, null, SandboxBattleRunner.MAX_BATTLE_DISK_BYTES);

        assertEquals(0, outcome.exitCode());
        long childPid = Long.parseLong(
                Files.readString(childPidFile).trim());
        assertProcessDead(childPid);
    }

    @Test
    void executeEnforcesPerBattleDiskQuota(@TempDir Path tempDir)
            throws Exception {
        Path stdout = tempDir.resolve("stdout.log");
        Path stderr = tempDir.resolve("stderr.log");
        SandboxBattleRunner.ProcessOutcome outcome = SandboxBattleRunner.execute(
                List.of("/bin/sh", "-c",
                        "dd if=/dev/zero of=scratch.bin bs=1024 count=2048 "
                                + "2>/dev/null; sleep 30"),
                tempDir,
                SandboxBattleRunner.scrubbedEnvironment(tempDir),
                Duration.ofSeconds(30),
                stdout, stderr, null, null,
                false, null, 1024L * 1024);

        assertTrue(outcome.diskQuotaExceeded());
        assertFalse(outcome.timedOut());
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

        // Issue #149: per-round re-instantiation failure attributes
        // to the culprit (previously matched no pattern).
        Files.writeString(stderr,
                "battle failed: cannot re-instantiate robot test.B: boom");
        assertEquals(1, SandboxBattleRunner.faultRobotIndex(
                stderr, recording, participants));

        // Trailing robot_error OOM: the named robot may be the
        // victim of the opponent's allocation — unattributable.
        Files.writeString(stderr, "some unrelated crash");
        Files.writeString(recording,
                "{\"type\":\"robot_error\",\"robot\":\"test.A\","
                        + "\"error\":\"java.lang.OutOfMemoryError: "
                        + "Java heap space\"}\n");
        assertEquals(-1, SandboxBattleRunner.faultRobotIndex(
                stderr, recording, participants));
    }

    /**
     * F2 / GHSA-569m-fg9g-3mh7: heap exhaustion is named
     * heap_exhaustion and charged to the robot behind on
     * score-so-far (last turn snapshot before the OOM), not
     * double-forfeited 0-0 and not charged to the robot named
     * in the robot_error (it may be the victim). Tied/unknown
     * stays a tracked double forfeit; an invalid recording's
     * snapshots are not trusted for score-so-far.
     */
    @Test
    void heapExhaustionChargedToRobotBehindOnScoreSoFar(
            @TempDir Path tempDir) throws Exception {
        List<String> participants = List.of("test.A", "test.B");
        Path stderr = tempDir.resolve("stderr.log");
        Path recording = tempDir.resolve("recording.jsonl");
        String turn = "{\"type\":\"turn\",\"robots\":["
                + "{\"name\":\"test.A\",\"score\":120.0},"
                + "{\"name\":\"test.B\",\"score\":300.0}]}\n";
        String oomError = "{\"type\":\"robot_error\","
                + "\"robot\":\"test.B\",\"error\":"
                + "\"java.lang.OutOfMemoryError: Java heap space\"}\n";

        // Victim B died of OOM while A was behind: A forfeits.
        Files.writeString(stderr, "some unrelated crash");
        Files.writeString(recording, turn + oomError);
        BattleFailureException failure =
                SandboxBattleRunner.afterStartFailure(
                        "sandbox_crash", "crashed", stderr, recording,
                        participants);
        assertEquals(BattleFailureException.Kind.ROBOT_FAULT,
                failure.kind());
        assertEquals(0, failure.faultRobotIndex());
        assertEquals("heap_exhaustion", failure.reason());

        // Engine thread died of OOM (stderr only): score-so-far
        // from the last snapshot overall.
        Files.writeString(stderr,
                "Exception in thread \"main\" "
                + "java.lang.OutOfMemoryError: Java heap space");
        Files.writeString(recording, turn);
        failure = SandboxBattleRunner.afterStartFailure(
                "sandbox_crash", "crashed", stderr, recording,
                participants);
        assertEquals(0, failure.faultRobotIndex());
        assertEquals("heap_exhaustion", failure.reason());

        // Tied score-so-far: tracked double forfeit.
        Files.writeString(stderr, "some unrelated crash");
        Files.writeString(recording,
                "{\"type\":\"turn\",\"robots\":["
                + "{\"name\":\"test.A\",\"score\":100.0},"
                + "{\"name\":\"test.B\",\"score\":100.0}]}\n"
                + oomError);
        failure = SandboxBattleRunner.afterStartFailure(
                "sandbox_crash", "crashed", stderr, recording,
                participants);
        assertEquals(
                BattleFailureException.Kind.UNATTRIBUTABLE_AFTER_START,
                failure.kind());
        assertEquals("heap_exhaustion", failure.reason());

        // No snapshot before the OOM: double forfeit, still named.
        Files.writeString(recording, oomError + turn);
        failure = SandboxBattleRunner.afterStartFailure(
                "sandbox_crash", "crashed", stderr, recording,
                participants);
        assertEquals(
                BattleFailureException.Kind.UNATTRIBUTABLE_AFTER_START,
                failure.kind());
        assertEquals("heap_exhaustion", failure.reason());

        // Invalid recording: snapshots untrusted, double forfeit.
        Files.writeString(recording, turn + oomError);
        failure = SandboxBattleRunner.afterStartFailure(
                "invalid_recording", "invalid", stderr, recording,
                participants);
        assertEquals(
                BattleFailureException.Kind.UNATTRIBUTABLE_AFTER_START,
                failure.kind());
        assertEquals("heap_exhaustion", failure.reason());

        // No OOM anywhere: unchanged generic double forfeit.
        Files.writeString(recording, turn);
        failure = SandboxBattleRunner.afterStartFailure(
                "sandbox_crash", "crashed", stderr, recording,
                participants);
        assertEquals(
                BattleFailureException.Kind.UNATTRIBUTABLE_AFTER_START,
                failure.kind());
        assertEquals("sandbox_crash", failure.reason());
        assertFalse(SandboxBattleRunner.heapEvidence(
                stderr, recording, participants).oom());
    }

    /**
     * Issue #149: structured engine markers attribute sabotage to
     * the culprit alone, mirror pairings included; a shared
     * classname alone names nobody.
     */
    @Test
    void faultAttributionMarkersAndMirror(@TempDir Path tempDir)
            throws Exception {
        List<String> mirror = List.of("test.Mirror#1", "test.Mirror#2");
        Path stderr = tempDir.resolve("stderr.log");
        Path recording = tempDir.resolve("recording.jsonl");
        Files.writeString(recording, "{\"type\":\"turn\"}\n");

        // ROBOT_FAULT index marker: mirror-safe.
        Files.writeString(stderr,
                "ROBOT_CONTEXT index=1 phase=load\n"
                        + "ROBOT_CONTEXT index=-1 phase=engine\n"
                        + "battle failed: ROBOT_FAULT index=1 "
                        + "reason=instantiate: cannot instantiate "
                        + "robot /tmp/robot2.jar: boom\n");
        assertEquals(1, SandboxBattleRunner.faultRobotIndex(
                stderr, recording, mirror));

        // Died inside robot 0's constructor: context never cleared.
        Files.writeString(stderr,
                "ROBOT_CONTEXT index=0 phase=load\n"
                        + "ROBOT_CONTEXT index=-1 phase=engine\n"
                        + "ROBOT_CONTEXT index=0 phase=reset\n");
        assertEquals(0, SandboxBattleRunner.faultRobotIndex(
                stderr, recording, mirror));

        // Context cleared: death was in engine code, unattributable.
        Files.writeString(stderr,
                "ROBOT_CONTEXT index=0 phase=reset\n"
                        + "ROBOT_CONTEXT index=-1 phase=engine\n");
        assertEquals(-1, SandboxBattleRunner.faultRobotIndex(
                stderr, recording, mirror));

        // Legacy mirror evidence: identity and jar copy attribute,
        // the shared classname alone does not.
        Files.writeString(stderr,
                "cannot re-instantiate robot test.Mirror#2: boom");
        assertEquals(1, SandboxBattleRunner.faultRobotIndex(
                stderr, recording, mirror));
        Files.writeString(stderr,
                "cannot instantiate robot test.Mirror "
                        + "from /tmp/battle/robot2.jar");
        assertEquals(1, SandboxBattleRunner.faultRobotIndex(
                stderr, recording, mirror));
        Files.writeString(stderr,
                "cannot instantiate robot test.Mirror: boom");
        assertEquals(-1, SandboxBattleRunner.faultRobotIndex(
                stderr, recording, mirror));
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

    /** Issue #156: supervisor reads never follow symlinks. */
    @Test
    void supervisorReadsDoNotFollowSymlinks(@TempDir Path tempDir)
            throws Exception {
        Path secret = tempDir.resolve("secret.txt");
        Files.writeString(secret,
                "ROBOT_FAULT index=1 reason=instantiate\n");
        Path stderr = tempDir.resolve("stderr.log");
        Files.createSymbolicLink(stderr, secret);
        Path recording = tempDir.resolve("recording.jsonl");
        Files.createSymbolicLink(recording, secret);
        assertEquals(-1, SandboxBattleRunner.faultRobotIndex(
                stderr, recording, List.of("test.A", "test.B")));
        assertThrows(IOException.class,
                () -> SandboxBattleRunner.readStdoutLines(stderr));
        assertFalse(SandboxBattleRunner.isRegularNoFollow(stderr));
        assertTrue(SandboxBattleRunner.isRegularNoFollow(secret));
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

    /** #162: supervisor reads are bounded regardless of file size. */
    @Test
    void boundedSupervisorReads(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("stderr.log");
        Files.writeString(file, "x".repeat(100_000) + "TAIL");
        assertEquals("TAIL", SandboxBattleRunner.readTail(file, 4)
                .substring(0, 4));
        assertThrows(IOException.class, () ->
                SandboxBattleRunner.readLinesCapped(file, 1024));
        assertEquals(1, SandboxBattleRunner
                .readLinesCapped(file, 1_000_000).size());
    }

    /** #162: a quarantined UID is never leased again. */
    @Test
    void uidPoolQuarantine() throws Exception {
        SandboxBattleRunner.UidPool pool =
                new SandboxBattleRunner.UidPool(20001, 2);
        SandboxBattleRunner.UidLease first = pool.lease();
        int quarantinedUid = first.uid;
        first.quarantine();
        assertTrue(pool.isQuarantined(quarantinedUid));
        SandboxBattleRunner.UidLease second = pool.lease();
        assertNotEquals(quarantinedUid, second.uid);
        second.close();
        // Only the surviving UID circulates now.
        SandboxBattleRunner.UidLease third = pool.lease();
        assertEquals(second.uid, third.uid);
        third.close();
    }

    /** #162: scratch bytes owned by the leased UID outside the
     * temp dir count toward the disk quota. */
    @Test
    void scratchBytesOwnedByCountsUidFiles() throws Exception {
        // Directly under /tmp, the scratch area the quota now
        // accounts (@TempDir may live elsewhere in CI).
        Path dir = Files.createTempDirectory(
                Path.of("/tmp"), "scratch-quota-test-");
        try {
            Path scratchFile = dir.resolve("scratch.bin");
            Files.write(scratchFile, new byte[4096]);
            int uid = (Integer) Files.getAttribute(dir, "unix:uid");
            long counted = SandboxBattleRunner.scratchBytesOwnedBy(
                    uid, dir.resolve("elsewhere"), Long.MAX_VALUE);
            assertTrue(counted >= 4096, "counted " + counted);
            long excluded = SandboxBattleRunner.scratchBytesOwnedBy(
                    uid, dir, Long.MAX_VALUE);
            assertTrue(excluded < counted,
                    "excluded " + excluded + " counted " + counted);
        } finally {
            Files.deleteIfExists(dir.resolve("scratch.bin"));
            Files.deleteIfExists(dir);
        }
    }
}
