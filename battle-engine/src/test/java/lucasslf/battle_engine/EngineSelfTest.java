package lucasslf.battle_engine;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lucasslf.battle_engine.recording.JsonLinesRecordingWriter;
import lucasslf.battle_engine.recording.RecordingReader;
import lucasslf.battle_engine.test.AccelRobot;
import lucasslf.battle_engine.test.AdjustTurnRobot;
import lucasslf.battle_engine.test.AimerRobot;
import lucasslf.battle_engine.test.BackMoverRobot;
import lucasslf.battle_engine.test.ClockCheckRobot;
import lucasslf.battle_engine.test.DiagWallRobot;
import lucasslf.battle_engine.test.DrainerRobot;
import lucasslf.battle_engine.test.DroidSweeperRobot;
import lucasslf.battle_engine.test.DuelRobot;
import lucasslf.battle_engine.test.GunRadarRobot;
import lucasslf.battle_engine.test.GunTurnIdleRobot;
import lucasslf.battle_engine.test.MoverRobot;
import lucasslf.battle_engine.test.NoOpRobot;
import lucasslf.battle_engine.test.RamCycleRobot;
import lucasslf.battle_engine.test.RammerRobot;
import lucasslf.battle_engine.test.RescanRobot;
import lucasslf.battle_engine.test.RoundNumRobot;
import lucasslf.battle_engine.test.ScanFireRobot;
import lucasslf.battle_engine.test.ScanLoggerRobot;
import lucasslf.battle_engine.test.AllEventsRobot;
import lucasslf.battle_engine.test.ExecInStatusRobot;
import lucasslf.battle_engine.test.GraphicsProbeRobot;
import lucasslf.battle_engine.test.CaptureFloodRobot;
import lucasslf.battle_engine.test.NameRecorderRobot;
import lucasslf.battle_engine.test.StatusTimeRobot;
import lucasslf.battle_engine.test.LeadProbeRobot;
import lucasslf.battle_engine.test.LifecycleEventsRobot;
import lucasslf.battle_engine.test.CpuBudgetRobot;
import lucasslf.battle_engine.test.MirrorRobot;
import lucasslf.battle_engine.test.ThreadSpawnerRobot;
import lucasslf.battle_engine.test.WaitScanRobot;
import lucasslf.battle_engine.test.SkipFreezeRobot;
import lucasslf.battle_engine.test.QuotaRobot;
import lucasslf.battle_engine.test.OverkillRobot;
import lucasslf.battle_engine.test.SabotageOutputRobot;
import lucasslf.battle_engine.test.ConstructorFailRobot;
import lucasslf.battle_engine.test.HeavyConstructorRobot;
import lucasslf.battle_engine.test.ResidualsRobot;
import lucasslf.battle_engine.test.LifecycleProbeRobot;
import lucasslf.battle_engine.test.MatesProbeRobot;
import lucasslf.battle_engine.test.ReturnProbeRobot;
import lucasslf.battle_engine.test.SetTurnProbeRobot;
import lucasslf.battle_engine.test.ShootAwayRobot;
import lucasslf.battle_engine.test.ShooterRobot;
import lucasslf.battle_engine.test.SniperRobot;
import lucasslf.battle_engine.test.TurnMoveRobot;
import lucasslf.battle_engine.test.WallAdvancedRobot;
import lucasslf.battle_engine.test.WallRobot;
import lucasslf.battle_engine.test.WallSlowRobot;
import robocode.Rules;

/**
 * Plain-Java self-test runner (no test framework — the module has
 * zero dependencies by design). Exits 0 when every check passes,
 * 1 otherwise. Run via {@code sh battle-engine/build.sh}.
 */
public final class EngineSelfTest {

    private static int failures;

    private EngineSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        testNoOpBattleDrawsAllRounds();
        testDeterminism();
        testSeedSecrecyAndFreshness();
        testNonDefaultConfig();
        testShooting();
        testMoverMoves();
        testBackMoveCompletes();
        testScanTriggeredFireUsesScanHeading();
        testInactivityDrain();
        testSharedInactivityCounter();
        testRamDamageResetsInactivity();
        testActiveRobotNotFlagged();
        testInconclusiveBattleKill();
        testMovementPhysicsUnits();
        testDecelerationProfile();
        testAdjustTurnMath();
        testTurnRateVsVelocity();
        testWallStop();
        testWallDamageAdvancedOnly();
        testWallHitEventAtLowSpeed();
        testWallSlide();
        testGunRadarTurnRates();
        testGunTurnIdleTurn();
        testScanRuleGeometry();
        testSlowSweepScans();
        testStationaryRadarNoScan();
        testRescanFrozenRadar();
        testDroidNeverScans();
        testGunHeatInitial();
        testBulletFlight();
        testBulletRulesValues();
        testBulletDamageAndEnergy();
        testBulletBulletCollision();
        testSegmentIntersection();
        testBulletBulletMovingCase();
        testGetRoundNumZeroBased();
        testTurnOrderBulletsBeforeRobots();
        testRobotCollisionCancelsMove();
        testRecordingReplays();
        testEventTimeEqualsHandlerClock();
        testSetTurnReplaces();
        testGraphicsNonNull();
        testCaptureCaps();
        testTeammatesNullForLoneRobot();
        testRunReturnStillDispatchesEvents();
        testFreshInstancePerRound();
        testSetFireHonorsLead();
        testExecuteInStatusDispatchesScan();
        testStatusTimeEqualsEventTime();
        testGetAllEventsContents();
        testVersionedRobotNames();
        testRobotLoaderPropertiesAndManifest();
        testAllowlistClassLoader();
        testConditionNames();
        testLifecycleEventsAndFireSemantics();
        testWaitForTicksAndScanFlag();
        testPerRobotCpuBudget();
        testSpawnedThreadCpuCharged();
        testSameClassnameMirror();
        testSkippedTurnRemainingFreeze();
        testDataQuotaEnforcement();
        testBulletOverkillCap();
        testOutputSabotageRoutedAndFaultAttribution();
        testEngineResiduals156();
        check("phase2 protocol conformance (slice 1)",
                ProtocolSelfTest.runAll() == 0);
        if (failures == 0) {
            System.out.println("EngineSelfTest: ALL CHECKS PASSED");
        } else {
            System.out.println("EngineSelfTest: " + failures + " CHECK(S) FAILED");
            System.exit(1);
        }
    }

    // --- checks -------------------------------------------------------

    /**
     * Slice 5, rewritten in the real-bot-compat work: two no-op robots
     * never fire and never get hit, so both start draining on turn 451
     * and die together from the drain at turn 1451. Spec section 13
     * is explicit that there is NO match kill for inactivity — "a
     * round with no activity ends only because the drain eventually
     * kills the robots" — so each round ends drawn and the battle
     * plays all its rounds (here 3, kept small so the test stays
     * fast and clear of the inconclusive backstop at 10 draws).
     * The old version of this test asserted a match kill at the end
     * of turn 451; that killed real-bot matches mid-battle (mirror
     * ladder: 6 of 11 pairings killed, e.g. DrussGT vs Wiggins in
     * round 13 of 50) and is removed. Scores stay 0 throughout
     * (drawn rounds score no survival; simultaneous deaths both
     * get a first, probe-proven pass 5).
     */
    private static void testNoOpBattleDrawsAllRounds() throws Exception {
        UUID battleId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        BattleConfig config = BattleConfig.builder().seed(42).rounds(3).build();
        Path recordingFile = Files.createTempFile("noop-battle-", ".jsonl");
        try {
            List<BattleResult> results;
            try (JsonLinesRecordingWriter recording = new JsonLinesRecordingWriter(recordingFile)) {
                BattleEngine engine = new BattleEngine(battleId, config, recording);
                results = engine.runBattle(List.of(
                        RobotSpec.fromInstance("NoOpA", new NoOpRobot()),
                        RobotSpec.fromInstance("NoOpB", new NoOpRobot())));
            }
            check("no-op: two results", results.size() == 2);
            for (BattleResult r : results) {
                // Three drawn rounds: no survival, score 0, but
                // simultaneous deaths both get a first.
                check("no-op: " + r.robotName() + " score == 0", r.score() == 0);
                check("no-op: " + r.robotName() + " survival == 0", r.survival() == 0);
                check("no-op: " + r.robotName() + " firsts == 3", r.firsts() == 3);
                check("no-op: " + r.robotName() + " seconds == 0", r.seconds() == 0);
            }
            long rounds = countLines(recordingFile, "\"type\":\"round_started\"");
            long turns = countLines(recordingFile, "\"type\":\"turn\"");
            check("no-op: 3 round_started events (all rounds played)", rounds == 3);
            check("no-op: 4356 turn events (3 x 1452, drain deaths on turn 1451)",
                    turns == 4356);
            check("no-op: no match_killed event",
                    countLines(recordingFile, "\"type\":\"match_killed\"") == 0);
            check("no-op: battle_ended event present",
                    countLines(recordingFile, "\"type\":\"battle_ended\"") == 1);
            check("no-op: battle_ended reason is completed",
                    countLines(recordingFile, "\"endReason\":\"completed\"") == 1);
            check("no-op: 3 round_ended events (drawn rounds still end)",
                    countLines(recordingFile, "\"type\":\"round_ended\"") == 3);
        } finally {
            Files.deleteIfExists(recordingFile);
        }
    }

    /** Same config + seed + robots = byte-identical recording. */
    private static void testDeterminism() throws Exception {
        UUID battleId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        // Generous CPU wait: the per-turn deadline is wall-clock
        // (old engine's CPU slice is too), so determinism is only
        // claimed when no robot is deadline-bound.
        BattleConfig config = BattleConfig.builder().seed(7).rounds(3).maxTurnsPerRound(200)
                .maxTurnWaitMillis(1000).build();
        String first = runToString(battleId, config, "MoverA", "MoverB");
        String second = runToString(battleId, config, "MoverA", "MoverB");
        check("determinism: identical recordings for same config+seed", first.equals(second));
        check("determinism: recording is non-trivial", first.length() > 10_000);
        check("determinism: recording carries no seed field",
                !first.contains("\"seed\""));
    }

    /**
     * Seed secrecy/freshness: default seeds are fresh per builder,
     * withRounds carries the seed (so per-battle callers must follow
     * with withSeed), per-round HMAC streams are deterministic but
     * independent across round/purpose/master seed, and neither the
     * recording JSON nor a full recording contains the seed. The
     * DemoBattle CLI accepts the seed only via --seed-stdin:
     * malformed/missing/overlong lines and the removed --seed argv
     * option exit 1 without echoing the value, and a valid stdin
     * seed runs deterministically without reaching the recording.
     */
    private static void testSeedSecrecyAndFreshness() throws Exception {
        check("seed: fresh default seed per builder",
                BattleConfig.builder().build().seed()
                        != BattleConfig.builder().build().seed());
        check("seed: fresh default seed per defaults()",
                BattleConfig.defaults().seed() != BattleConfig.defaults().seed());

        long pinnedSeed = 424242424242L;
        BattleConfig pinned = BattleConfig.builder()
                .seed(pinnedSeed).rounds(3).build();
        check("seed: withRounds carries the seed",
                pinned.withRounds(7).seed() == pinnedSeed
                        && pinned.withRounds(7).rounds() == 7);
        check("seed: withSeed after withRounds replaces only the seed",
                pinned.withRounds(7).withSeed(99).seed() == 99
                        && pinned.withRounds(7).withSeed(99).rounds() == 7
                        && pinned.seed() == pinnedSeed && pinned.rounds() == 3);
        check("seed: recording config JSON has no seed field or value",
                !pinned.toJson().contains("\"seed\"")
                        && !pinned.toJson().contains(Long.toString(pinnedSeed)));

        check("seed: roundRandom deterministic for same round+purpose",
                pinned.roundRandom(1, "placement").nextLong()
                        == pinned.roundRandom(1, "placement").nextLong());
        check("seed: roundRandom differs across rounds",
                pinned.roundRandom(1, "placement").nextLong()
                        != pinned.roundRandom(2, "placement").nextLong());
        check("seed: roundRandom differs across purposes",
                pinned.roundRandom(1, "placement").nextLong()
                        != pinned.roundRandom(1, "bullets").nextLong());
        check("seed: roundRandom differs across master seeds",
                pinned.roundRandom(1, "placement").nextLong()
                        != pinned.withSeed(99).roundRandom(1, "placement").nextLong());

        String recording = runSpecsToString(
                UUID.fromString("22222222-2222-2222-2222-222222222223"),
                BattleConfig.builder().seed(pinnedSeed).rounds(1)
                        .maxTurnsPerRound(10).build(),
                RobotSpec.fromInstance("MoverA", new MoverRobot()),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        check("seed: full recording has no seed field or value",
                !recording.contains("\"seed\"")
                        && !recording.contains(Long.toString(pinnedSeed)));

        // DemoBattle: no --seed argv, bounded --seed-stdin only.
        DemoResult malformed = runDemoBattle("987654321-not-a-seed\n",
                "--seed-stdin");
        check("seed: DemoBattle malformed stdin seed exits 1 without echoing it",
                malformed.exitCode() == 1
                        && !malformed.output().contains("987654321"));
        DemoResult missing = runDemoBattle("", "--seed-stdin");
        check("seed: DemoBattle missing stdin seed exits 1",
                missing.exitCode() == 1);
        DemoResult overlong = runDemoBattle("9".repeat(100) + "\n",
                "--seed-stdin");
        check("seed: DemoBattle overlong stdin seed exits 1 without echoing it",
                overlong.exitCode() == 1
                        && !overlong.output().contains("9".repeat(50)));
        DemoResult argvSeed = runDemoBattle("", "--seed", "987654321234");
        check("seed: DemoBattle --seed argv rejected without echoing the value",
                argvSeed.exitCode() == 1
                        && !argvSeed.output().contains("987654321234"));

        // Valid stdin delivery: same seed twice = identical
        // recording, and the seed value never reaches it.
        Path jar = buildNoOpJar();
        Path recordingA = Files.createTempFile("seed-demo-a-", ".jsonl");
        Path recordingB = Files.createTempFile("seed-demo-b-", ".jsonl");
        try {
            DemoResult first = runDemoBattle(pinnedSeed + "\n",
                    jar.toString(), "--seed-stdin", "--rounds", "1",
                    "--max-turns", "5", "--recording", recordingA.toString());
            DemoResult second = runDemoBattle(pinnedSeed + "\n",
                    jar.toString(), "--seed-stdin", "--rounds", "1",
                    "--max-turns", "5", "--recording", recordingB.toString());
            String recorded = Files.readString(recordingA, StandardCharsets.UTF_8);
            check("seed: DemoBattle --seed-stdin runs the battle",
                    first.exitCode() == 0 && second.exitCode() == 0
                            && first.output().contains("BattleResult"));
            check("seed: DemoBattle stdin seed is deterministic",
                    recorded.equals(Files.readString(
                            recordingB, StandardCharsets.UTF_8)));
            check("seed: DemoBattle recording has no seed field or value",
                    !recorded.contains("\"seed\"")
                            && !recorded.contains(Long.toString(pinnedSeed)));
        } finally {
            Files.deleteIfExists(jar);
            Files.deleteIfExists(recordingA);
            Files.deleteIfExists(recordingB);
        }
    }

    private record DemoResult(int exitCode, String output) {
    }

    /**
     * Runs DemoBattle in a subprocess with the given stdin. The
     * first extra arg, when it is a jar path, is the robot jar;
     * otherwise a nonexistent jar is named (seed/argument errors
     * exit before any jar is loaded).
     */
    private static DemoResult runDemoBattle(String stdin, String... extraArgs)
            throws Exception {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                "lucasslf.battle_engine.DemoBattle",
                "22222222-2222-2222-2222-222222222224"));
        if (extraArgs.length == 0 || extraArgs[0].startsWith("--")) {
            command.add("no-such-robot.jar");
        }
        command.addAll(List.of(extraArgs));
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true).start();
        try (OutputStream childStdin = process.getOutputStream()) {
            childStdin.write(stdin.getBytes(StandardCharsets.UTF_8));
        }
        String output = new String(process.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        return new DemoResult(process.waitFor(), output);
    }

    /** A tiny jar around NoOpRobot, as in testVersionedRobotNames. */
    private static Path buildNoOpJar() throws Exception {
        Path jar = Files.createTempFile("seed-noop-robot-", ".jar");
        String classPath = "lucasslf/battle_engine/test/NoOpRobot.class";
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(
                    "lucasslf/battle_engine/test/NoOpRobot.properties"));
            out.write(("robot.version=1.0\n"
                    + "robot.classname=lucasslf.battle_engine.test.NoOpRobot\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new JarEntry(classPath));
            try (InputStream in = EngineSelfTest.class.getClassLoader()
                    .getResourceAsStream(classPath)) {
                in.transferTo(out);
            }
            out.closeEntry();
        }
        return jar;
    }

    /**
     * A non-default config runs, and a different seed changes the
     * battle. The pair is a DuelRobot (fires forever, so it stays
     * active) against a NoOp: the NoOp drains or is shot and dies
     * each round, so all 10 rounds complete.
     */
    private static void testNonDefaultConfig() throws Exception {
        UUID battleId = UUID.fromString("33333333-3333-3333-3333-333333333333");
        BattleConfig config = BattleConfig.builder()
                .seed(99).rounds(10).battlefieldWidth(1000).battlefieldHeight(800).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("DuelA", new DuelRobot()),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        check("config: 10 round_started events", countOccurrences(recording, "\"type\":\"round_started\"") == 10);
        check("recording: participant details recorded",
                recording.contains("\"participantDetails\":[{\"identity\":\"DuelA\",\"name\":\"DuelA\"")
                        && recording.contains("\"displayName\":\"DuelA\""));
        check("recording: prevRadarHeading recorded",
                recording.contains("\"prevRadarHeading\":"));
        check("recording: explosions array recorded",
                recording.contains("\"explosions\":["));
        check("config: battle_started records 1000x800",
                recording.contains("\"battlefieldWidth\":1000")
                        && recording.contains("\"battlefieldHeight\":800"));
        String otherSeed = runSpecsToString(battleId,
                BattleConfig.builder().seed(100).rounds(10).battlefieldWidth(1000).battlefieldHeight(800).build(),
                RobotSpec.fromInstance("DuelA", new DuelRobot()),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        check("config: different seed gives a different battle", !recording.equals(otherSeed));
    }

    /** Firing works: shots are recorded and bullets resolve. */
    private static void testShooting() throws Exception {
        UUID battleId = UUID.fromString("44444444-4444-4444-4444-444444444444");
        BattleConfig config = BattleConfig.builder().seed(3).rounds(2).build();
        String recording;
        List<BattleResult> results;
        StringWriter out = new StringWriter();
        try (JsonLinesRecordingWriter writer = new JsonLinesRecordingWriter(out)) {
            BattleEngine engine = new BattleEngine(battleId, config, writer);
            // DuelRobot fires forever (a ShooterRobot stops after 40
            // iterations and goes idle, so a NoOp target would drain
            // and the round would end in round 1 — drawn, or a
            // Shooter win if the target took bullet damage — and
            // round 2 would still run, since the match is never
            // killed for inactivity).
            results = engine.runBattle(List.of(
                    RobotSpec.fromInstance("Shooter", new DuelRobot()),
                    RobotSpec.fromInstance("Target", new NoOpRobot())));
        }
        recording = out.toString();
        // The gun starts each round hot (3.0, slice 4), so the first
        // ~30 turns of a round produce no shots; the shooter fires
        // every 13th turn once it has aimed, so shots happen in both
        // rounds.
        check("shooting: at least one shot per round recorded",
                countOccurrences(recording, "\"type\":\"shot\"") >= 2);
        check("shooting: bullets resolve (hit or missed)",
                countOccurrences(recording, "\"type\":\"bullet_missed\"")
                        + countOccurrences(recording, "\"type\":\"bullet_hit\"") > 0);
        check("shooting: both robots have results", results.size() == 2);
    }

    /** A mover's position actually changes across turns. */
    private static void testMoverMoves() throws Exception {
        UUID battleId = UUID.fromString("55555555-5555-5555-5555-555555555555");
        BattleConfig config = BattleConfig.builder().seed(11).rounds(1).maxTurnsPerRound(120).build();
        String recording = runToString(battleId, config, "MoverA", "NoOpB");
        double firstX = robotXAtTurn(recording, "MoverA", 0);
        double laterX = robotXAtTurn(recording, "MoverA", 100);
        check("mover: position changes across turns", firstX != laterX);
    }

    // --- slice 6: back move + scan-triggered fire --------------------

    /**
     * Slice 6: back(100) moves exactly 100 px and completes in 18
     * turns, like ahead(100). The engine once consumed the remaining
     * distance with |step|, which diverges for a negative remainder:
     * back(100) never returned and the robot drifted backward until
     * a wall stopped it (BackProbe: 499.7 px, returned only via the
     * wall on turn 67). Here the turn-0 position is already 1 px
     * along the move, so the displacement to the stopped position is
     * 99 px, and the robot must be stationary from turn 25 on.
     */
    private static void testBackMoveCompletes() throws Exception {
        UUID battleId = UUID.fromString("77777777-7777-7777-7777-777777777777");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1).maxTurnsPerRound(120).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Back", new BackMoverRobot()),
                RobotSpec.fromInstance("Idle", new NoOpRobot()));
        TurnState start = turnState(recording, "Back", 0);
        TurnState stopped = turnState(recording, "Back", 25);
        TurnState late = turnState(recording, "Back", 100);
        double moved = Math.hypot(stopped.x() - start.x(), stopped.y() - start.y());
        check("back: back(100) moves 99 px from the turn-0 position (100 total)",
                Math.abs(moved - 99.0) < 1.0);
        check("back: robot is stationary after the move (turn 25 == turn 100)",
                Math.abs(stopped.x() - late.x()) < 0.001 && Math.abs(stopped.y() - late.y()) < 0.001);
    }

    /**
     * Slice 6: a shot fired from onScannedRobot flies along the gun
     * heading at the scan — the bearing to the target's centre — not
     * the heading after the turn's gun rotation. The old engine
     * fires with the gun on the target (snapshot batch, 50,286
     * bullets: aim error mean 0.02 deg, median 0.00); this engine
     * used to dispatch the scan after the turn, when the gun had
     * swept ~5 deg past the target, halving the hit rate (0.21 vs
     * 0.42). The target is stationary, so the bearing is constant
     * and the first accepted shot must match it within 2 deg.
     */
    private static void testScanTriggeredFireUsesScanHeading() throws Exception {
        UUID battleId = UUID.fromString("88888888-8888-8888-8888-888888888888");
        BattleConfig config = BattleConfig.builder().seed(7).rounds(1).maxTurnsPerRound(200).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Shooter", new ScanFireRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        // First accepted shot: its turn and heading.
        int shotAt = recording.indexOf("\"type\":\"shot\"");
        if (shotAt < 0) {
            check("scan-fire: a shot was fired", false);
            return;
        }
        int lineEnd = recording.indexOf('\n', shotAt);
        String line = lineEnd < 0 ? recording.substring(shotAt) : recording.substring(shotAt, lineEnd);
        long turn = Long.parseLong(line.split("\"turn\":")[1].split(",")[0]);
        double heading = Double.parseDouble(line.split("\"heading\":")[1].split("}")[0]);
        TurnState shooter = turnState(recording, "Shooter", turn);
        TurnState target = turnState(recording, "Target", turn);
        double bearing = Math.toDegrees(Math.atan2(target.x() - shooter.x(), target.y() - shooter.y()));
        double err = Math.abs(normalizeDegrees(heading - bearing));
        check("scan-fire: first shot flies along the scan bearing (err " + String.format("%.2f", err) + " deg < 2)",
                err < 2.0);
    }

    // --- slice 5: inactivity and match kill -------------------------

    /**
     * Slice 5: the drain itself. Two idle robots: no drain for the
     * first 450 turns (energy still 100.0 on turn 450), then -0.1
     * per turn from turn 451 (99.9 on turn 451) — the old engine's
     * measured rule (drain starts turn 452 in its 1-based turns;
     * ours are 0-based, so 451). Movement does not reset the
     * counter: the mover drains on exactly the same turn as the
     * no-op. The killed battle is deterministic: same config
     * + seed = byte-identical recording.
     */
    private static void testInactivityDrain() throws Exception {
        UUID battleId = UUID.fromString("12121212-1212-1212-1212-121212121212");
        // Generous wait: determinism is only claimed when no robot
        // is deadline-bound (see testDeterminism).
        BattleConfig config = BattleConfig.builder().seed(21).rounds(1)
                .maxTurnWaitMillis(1000).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Mover", new MoverRobot()),
                RobotSpec.fromInstance("Still", new NoOpRobot()));
        check("inactivity: no drain before turn 451 (energy 100.0 on turn 450)",
                Math.abs(turnState(recording, "Still", 450).energy() - 100.0) < 0.001);
        check("inactivity: drain starts on turn 451 (-0.1, energy 99.9)",
                Math.abs(turnState(recording, "Still", 451).energy() - 99.9) < 0.001);
        // The mover is a basic robot, so it takes no wall damage
        // (advanced-only, spec section 7) even if it backs into a
        // wall mid-round — its absolute energy is 100 before the
        // drain, and its drop from turn 450 to 451 is exactly the
        // 0.1 drain, on the same turn as the stationary robot:
        // movement does not reset it.
        check("inactivity: movement does not reset the counter (mover drains on turn 451 too)",
                Math.abs((turnState(recording, "Mover", 450).energy()
                        - turnState(recording, "Mover", 451).energy()) - 0.1) < 0.001);
        // No match kill for inactivity (spec section 13): the drain
        // runs until both robots die at turn 1451, the round ends
        // drawn, and the battle ends normally — it does not stop at
        // turn 451 the way the old inactivity kill did.
        check("inactivity: no match_killed event",
                countOccurrences(recording, "\"type\":\"match_killed\"") == 0);
        check("inactivity: round ends drawn after 1452 turns (turns 0..1451)",
                countOccurrences(recording, "\"type\":\"turn\"") == 1452
                        && countOccurrences(recording, "\"type\":\"round_ended\"") == 1);
        check("inactivity: battle_ended reason is completed",
                recording.contains("\"endReason\":\"completed\""));
        String again = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Mover", new MoverRobot()),
                RobotSpec.fromInstance("Still", new NoOpRobot()));
        check("inactivity: killed battle is deterministic (identical recordings)",
                recording.equals(again));
    }

    /**
     * Remaining-divergences item 3: the inactivity counter is ONE
     * shared counter for the whole battle (spec section 13). A
     * ShootAwayRobot firing power-1 shots into the wall (never
     * hitting anything) loses 1 energy per shot, so the cumulative
     * loss reaches 10 every ~10 shots and the counter keeps
     * resetting — a quiet NoOp opponent must never drain, even
     * hundreds of turns past the 450-turn threshold. Under the old
     * per-robot model the NoOp drained from turn 451 and died at
     * ~1451 while the shooter kept firing.
     */
    private static void testSharedInactivityCounter() throws Exception {
        UUID battleId = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1).maxTurnsPerRound(700).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Shooter", new ShootAwayRobot()),
                RobotSpec.fromInstance("Quiet", new NoOpRobot()));
        long lastTurn = maxTurn(recording);
        check("shared inactivity: the battle runs past turn 600 (no early match kill)",
                lastTurn >= 600);
        if (lastTurn >= 600) {
            check("shared inactivity: the quiet robot never drains (energy 100.0 on turn 600)",
                    Math.abs(turnState(recording, "Quiet", 600).energy() - 100.0) < 1e-9);
            check("shared inactivity: the shooter did fire (its energy fell)",
                    turnState(recording, "Shooter", 600).energy() < 100.0);
        }
        check("shared inactivity: no match_killed event",
                countOccurrences(recording, "\"type\":\"match_killed\"") == 0);
    }

    /**
     * Remaining-divergences item 3: ram damage feeds the shared
     * inactivity accumulator (spec section 13) — each ram costs
     * both robots 0.6 energy (1.2 total), so ~9 rams reset the
     * counter. A RamCycleRobot ramming a quiet NoOp about once
     * every ~15 turns must keep both drain-free: the NoOp's energy
     * on turn 600 is exactly 100 minus 0.6 per ram (counted from
     * the recording's robot_hit lines), with no 0.1/turn drain
     * component on top. Under a model where rams do not count, the
     * drain would start on turn 451 and the NoOp would be ~15
     * energy lower by turn 600.
     */
    private static void testRamDamageResetsInactivity() throws Exception {
        UUID battleId = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1).maxTurnsPerRound(700).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Rammer", new RamCycleRobot()),
                RobotSpec.fromInstance("Quiet", new NoOpRobot()));
        List<Long> rams = eventTurns(recording, "robot_hit", "\"robotB\":\"Quiet\"");
        long ramsTo600 = rams.stream().filter(t -> t <= 600).count();
        double expected = 100.0 - 0.6 * ramsTo600;
        check("ram inactivity: rams happened (more than 10 by turn 600)", ramsTo600 > 10);
        long lastTurn = maxTurn(recording);
        check("ram inactivity: the battle runs past turn 600 (no early match kill)",
                lastTurn >= 600);
        if (lastTurn >= 600) {
            check("ram inactivity: the quiet robot lost exactly 0.6 per ram, no drain",
                    Math.abs(turnState(recording, "Quiet", 600).energy() - expected) < 1e-9);
        }
        check("ram inactivity: no match_killed event",
                countOccurrences(recording, "\"type\":\"match_killed\"") == 0);
    }

    /**
     * Slice 5: a robot that keeps firing is never flagged inactive.
     * A DuelRobot (fires every 13th turn) against a NoOp completes
     * its round with a winner, no match_killed event, and
     * battle_ended reason "completed" — the kill only fires when
     * every robot still alive is draining.
     */
    private static void testActiveRobotNotFlagged() throws Exception {
        UUID battleId = UUID.fromString("13131313-1313-1313-1313-131313131313");
        BattleConfig config = BattleConfig.builder().seed(3).rounds(1).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Duel", new DuelRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        check("active: no match_killed event in a real fight",
                countOccurrences(recording, "\"type\":\"match_killed\"") == 0);
        check("active: battle_ended reason is completed",
                countOccurrences(recording, "\"endReason\":\"completed\"") == 1);
        check("active: the round completes with a winner",
                countOccurrences(recording, "\"type\":\"round_ended\"") == 1
                        && recording.contains("\"winner\":\"Duel\""));
    }

    /**
     * Slice 5: a battle that keeps drawing is inconclusive. Two
     * DuelRobots firing at each other in lockstep used to have every
     * volley collide mid-air, so every round drew — but under the
     * slice-7 segment rule parallel head-on volleys never collide,
     * so the DuelRobots hit each other and a 1000-turn round ends
     * with a winner. The draw is now forced by a short round cap:
     * with maxTurnsPerRound(100) neither robot can be killed in
     * time (a power-1 hit is 4 damage, ~6 shots per robot per
     * round), so every round ends at the cap with both alive (a
     * draw). With maxConsecutiveDraws(3) the match is killed after
     * round 3 of 5: only 3 rounds run, the reason is
     * "inconclusive", and the scores are as they stand (survival
     * for the 3 completed rounds; both alive at the cap, so both
     * share first each round).
     */
    private static void testInconclusiveBattleKill() throws Exception {
        UUID battleId = UUID.fromString("14141414-1414-1414-1414-141414141414");
        BattleConfig config = BattleConfig.builder().seed(1).rounds(5)
                .maxTurnsPerRound(100).maxConsecutiveDraws(3).build();
        StringWriter out = new StringWriter();
        List<BattleResult> results;
        try (JsonLinesRecordingWriter writer = new JsonLinesRecordingWriter(out)) {
            BattleEngine engine = new BattleEngine(battleId, config, writer);
            results = engine.runBattle(List.of(
                    RobotSpec.fromInstance("DuelA", new DuelRobot()),
                    RobotSpec.fromInstance("DuelB", new DuelRobot())));
        }
        String recording = out.toString();
        check("inconclusive: only 3 of 5 rounds run",
                countOccurrences(recording, "\"type\":\"round_started\"") == 3);
        check("inconclusive: match_killed reason is inconclusive",
                countOccurrences(recording, "\"reason\":\"inconclusive\"") == 1);
        check("inconclusive: battle_ended reason is inconclusive",
                countOccurrences(recording, "\"endReason\":\"inconclusive\"") == 1);
        for (BattleResult r : results) {
            // 3 completed capped rounds: +50 survival each, both
            // alive so both share first.
            check("inconclusive: " + r.robotName() + " survival == 150", r.survival() == 150);
            check("inconclusive: " + r.robotName() + " firsts == 3", r.firsts() == 3);
        }
    }

    // --- slice 2: movement/physics -----------------------------------

    /** Pure-function checks for the deceleration profile. */
    private static void testMovementPhysicsUnits() {
        check("physics: stoppingDistance(8) == 20", MovementPhysics.stoppingDistance(8) == 20);
        check("physics: stoppingDistance(7) == 16", MovementPhysics.stoppingDistance(7) == 16);
        check("physics: stoppingDistance(5) == 9", MovementPhysics.stoppingDistance(5) == 9);
        check("physics: stoppingDistance(1) == 1", MovementPhysics.stoppingDistance(1) == 1);
        check("physics: stoppingDistance(0) == 0", MovementPhysics.stoppingDistance(0) == 0);
        check("physics: maxVelocityForDistance(16, 8) == 7",
                MovementPhysics.maxVelocityForDistance(16, 8) == 7);
        check("physics: maxVelocityForDistance(20, 8) == 8",
                MovementPhysics.maxVelocityForDistance(20, 8) == 8);
        check("physics: maxVelocityForDistance(100, 8) == 8",
                MovementPhysics.maxVelocityForDistance(100, 8) == 8);
        check("physics: maxVelocityForDistance(1, 8) == 1",
                MovementPhysics.maxVelocityForDistance(1, 8) == 1);
        check("physics: nextVelocity(0, 100, 8) == 1", MovementPhysics.nextVelocity(0, 100, 8) == 1);
        check("physics: nextVelocity(8, 16, 8) == 7", MovementPhysics.nextVelocity(8, 16, 8) == 7);
        // Re-task edge: at velocity 8 with only 9 px left, the robot
        // cannot decelerate below 6 in one turn (deceleration limit
        // 2), so it moves 6 and the step clamp stops it exactly at
        // the destination on the next turn.
        check("physics: nextVelocity(8, 9, 8) == 6", MovementPhysics.nextVelocity(8, 9, 8) == 6);
        check("physics: nextVelocity(8, 0, 8) == 6", MovementPhysics.nextVelocity(8, 0, 8) == 6);
        check("physics: nextVelocity(-8, 100, 8) == -6",
                MovementPhysics.nextVelocity(-8, 100, 8) == -6);
        check("physics: nextVelocity(0, -100, 8) == -1",
                MovementPhysics.nextVelocity(0, -100, 8) == -1);
        check("physics: nextVelocity(0, 100, 2.5) == 1",
                MovementPhysics.nextVelocity(0, 100, 2.5) == 1);
        // Reversal blending (pass 4 MoveProbe/Move2Probe): braking
        // through zero blends deceleration and acceleration.
        check("physics: nextVelocity(3, -60, 8) == 1",
                MovementPhysics.nextVelocity(3, -60, 8) == 1);
        check("physics: nextVelocity(1, -60, 8) == -0.5",
                MovementPhysics.nextVelocity(1, -60, 8) == -0.5);
        check("physics: nextVelocity(1.5, -1000, 1.5) == -0.25",
                MovementPhysics.nextVelocity(1.5, -1000, 1.5) == -0.25);
        check("physics: nextVelocity(0.5, -1000, 0.5) == -0.5",
                MovementPhysics.nextVelocity(0.5, -1000, 0.5) == -0.5);
        check("physics: maxVelocityForDistance(5, 8) == 3.5",
                MovementPhysics.maxVelocityForDistance(5, 8) == 3.5);
    }

    /**
     * Slice 2: {@code ahead(100)} from rest follows the old engine's
     * smooth deceleration profile — velocities 1,2,3,4,5,6,7,8, then
     * 8s, then 7,5,3,1, and 0 on the next turn — and covers exactly
     * 100 px (probe trace: pass 4 Move2Probe).
     */
    private static void testDecelerationProfile() throws Exception {
        UUID battleId = UUID.fromString("66666666-6666-6666-6666-666666666666");
        // Seed 12, re-probed 2026-12-04 after per-round HMAC
        // sub-seeds changed spawns: seed 11 now wall-hits during
        // the 100 px move; 12 is clean (no wall/robot hit).
        BattleConfig config = BattleConfig.builder().seed(12).rounds(1).maxTurnsPerRound(120).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("AccelA", new AccelRobot()),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        double[] expected = {1, 2, 3, 4, 5, 6, 7, 8, 8, 8, 8, 8, 8, 8, 7, 5, 3, 1, 0};
        boolean profileOk = true;
        for (int t = 0; t < expected.length; t++) {
            double v = turnState(recording, "AccelA", t).velocity();
            if (Math.abs(v - expected[t]) > 1e-9) {
                profileOk = false;
                System.out.println("  profile mismatch at turn " + t + ": got " + v + ", want " + expected[t]);
            }
        }
        check("deceleration: velocity profile 1..8, cruise, 7,5,3,1,0", profileOk);
        TurnState start = turnState(recording, "AccelA", 0);
        TurnState end = turnState(recording, "AccelA", 18);
        double moved = Math.hypot(end.x() - start.x(), end.y() - start.y());
        // Tolerance 1e-3: the recording rounds positions to 4 decimals.
        check("deceleration: 99 px covered between turn 0 and turn 18 (100 total)",
                Math.abs(moved - 99) < 1e-3);
        check("deceleration: no wall hit during the move",
                countOccurrences(recording, "\"type\":\"wall_hit\"") == 0);
    }

    /**
     * Pass 4: adjust-flag turn math. With all adjust flags on, a
     * 30/50/70 body/gun/radar command rotates headings by 10/30/70
     * on the first turn — parent rotation counts toward the
     * gun/radar remaining amounts (old-engine Adjust2Probe matrix).
     */
    private static void testAdjustTurnMath() throws Exception {
        UUID battleId = UUID.fromString("66666666-6666-6666-6666-666666666667");
        BattleConfig config = BattleConfig.builder().seed(11).rounds(1)
                .maxTurnsPerRound(10).maxTurnWaitMillis(1000).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("AdjustA", new AdjustTurnRobot()),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        TurnState t0 = turnState(recording, "AdjustA", 0);
        TurnState t1 = turnState(recording, "AdjustA", 1);
        check("adjust: gun-body offset 20 after first turn (gun +30, body +10)",
                Math.abs(angleDelta(t0.heading(), t0.gunHeading()) - 20) < 1e-6);
        check("adjust: radar-gun offset 40 after first turn (radar +70, gun +30)",
                Math.abs(angleDelta(t0.gunHeading(), t0.radarHeading()) - 40) < 1e-6);
        check("adjust: gun-body offset 30 after second turn (gun done at +50)",
                Math.abs(angleDelta(t1.heading(), t1.gunHeading()) - 30) < 1e-6);
    }

    /**
     * Slice 2: the body turn rate for a turn comes from the velocity
     * at the START of that turn. From rest, moving ahead while
     * turning right, the heading deltas are 10, 9.25, 8.5, ... —
     * the first turn is 10 degrees even though the robot accelerates
     * to velocity 1 that same turn (old-engine probe 2).
     */
    private static void testTurnRateVsVelocity() throws Exception {
        UUID battleId = UUID.fromString("77777777-7777-7777-7777-777777777777");
        // Seed 12, re-probed 2026-12-04 after per-round HMAC
        // sub-seeds changed spawns: seed 11 now wall-hits during
        // the move; 12 is clean (no wall/robot hit).
        BattleConfig config = BattleConfig.builder().seed(12).rounds(1).maxTurnsPerRound(40).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Turner", new TurnMoveRobot()),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        check("turn rate: no wall hit during the move (clean measurement)",
                countOccurrences(recording, "\"type\":\"wall_hit\"") == 0);
        // Inter-turn heading deltas for turns 1..9: the turn applied
        // during turn k uses the velocity at the start of turn k.
        double[] expected = {9.25, 8.5, 7.75, 7, 6.25, 5.5, 4.75, 4, 4};
        boolean deltasOk = true;
        for (int k = 1; k <= expected.length; k++) {
            double d = headingDelta(recording, "Turner", k - 1, k);
            if (Math.abs(d - expected[k - 1]) > 1e-6) {
                deltasOk = false;
                System.out.println("  turn delta mismatch at turn " + k + ": got " + d + ", want " + expected[k - 1]);
            }
        }
        check("turn rate: heading deltas 9.25, 8.5, 7.75, 7, 6.25, 5.5, 4.75, 4, 4", deltasOk);
    }

    /**
     * Slice 2: a robot driving into a wall stops at a fixed
     * robotSize/2 (18 px) from the wall regardless of heading and
     * stays put. Wall damage is advanced-robots only (spec
     * section 7), so this basic WallRobot takes none — its energy
     * is unchanged across the hit (the damage rule itself is
     * pinned by testWallDamageAdvancedOnly).
     */
    private static void testWallStop() throws Exception {
        UUID battleId = UUID.fromString("88888888-8888-8888-8888-888888888888");
        BattleConfig config = BattleConfig.builder().seed(11).rounds(1).maxTurnsPerRound(300).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("WallA", new WallRobot()),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        long hitTurn = eventTurn(recording, "wall_hit", "WallA");
        check("wall: a wall_hit event is recorded", hitTurn >= 0);
        if (hitTurn < 0) {
            return;
        }
        TurnState atHit = turnState(recording, "WallA", hitTurn);
        TurnState beforeHit = turnState(recording, "WallA", hitTurn - 1);
        check("wall: velocity is 0 on the hit turn", atHit.velocity() == 0);
        check("wall: a basic robot takes no wall damage (energy unchanged)",
                Math.abs(beforeHit.energy() - atHit.energy()) < 1e-9);
        double margin = Math.min(Math.min(atHit.x(), 800 - atHit.x()),
                Math.min(atHit.y(), 600 - atHit.y()));
        check("wall: stopped exactly robotSize/2 (18 px) from the wall",
                Math.abs(margin - 18) < 1e-6);
        TurnState later = turnState(recording, "WallA", hitTurn + 5);
        check("wall: robot stays put after the hit",
                Math.abs(later.x() - atHit.x()) < 1e-9 && Math.abs(later.y() - atHit.y()) < 1e-9);
    }

    /**
     * Remaining-divergences item 2: wall damage is advanced-robots
     * only (spec section 7). Proven on the old engine: a basic robot
     * driving into a wall at |velocity| = 8 loses nothing, an
     * advanced robot loses max(|v| / 2 - 1, 0) = 3.0. This pins the
     * advanced half — the basic half is pinned by testWallStop.
     */
    private static void testWallDamageAdvancedOnly() throws Exception {
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
        BattleConfig config = BattleConfig.builder().seed(11).rounds(1).maxTurnsPerRound(300).build();
        WallAdvancedRobot wall = new WallAdvancedRobot();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("WallA", wall),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        long hitTurn = eventTurn(recording, "wall_hit", "WallA");
        check("wall damage: a wall_hit event is recorded", hitTurn >= 0);
        if (hitTurn >= 0) {
            TurnState atHit = turnState(recording, "WallA", hitTurn);
            TurnState beforeHit = turnState(recording, "WallA", hitTurn - 1);
            double expectedDamage = Math.max(0.5 * Math.abs(beforeHit.velocity()) - 1, 0);
            check("wall damage: an advanced robot loses max(|v|/2 - 1, 0)",
                    Math.abs((beforeHit.energy() - atHit.energy()) - expectedDamage) < 1e-9
                            && expectedDamage > 0);
        }
        check("wall damage: the robot observed the HitWallEvent",
                wall.wallHits() >= 1);
    }

    /**
     * Remaining-divergences item 2: the wall-hit notice fires on
     * every wall contact, whatever the damage. Proven on the old
     * engine: an advanced robot crawling at |velocity| = 1 gets the
     * notice with zero damage. This engine used to emit wall_hit
     * only when damage > 0, so low-speed contacts were silent.
     */
    private static void testWallHitEventAtLowSpeed() throws Exception {
        UUID battleId = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
        BattleConfig config = BattleConfig.builder().seed(11).rounds(1).maxTurnsPerRound(600).build();
        WallSlowRobot slow = new WallSlowRobot();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("SlowA", slow),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        long hitTurn = eventTurn(recording, "wall_hit", "SlowA");
        check("wall event: a wall_hit is recorded for a |v| = 1 contact", hitTurn >= 0);
        if (hitTurn >= 0) {
            TurnState atHit = turnState(recording, "SlowA", hitTurn);
            TurnState beforeHit = turnState(recording, "SlowA", hitTurn - 1);
            check("wall event: no energy lost on a zero-damage contact",
                    Math.abs(beforeHit.energy() - atHit.energy()) < 1e-9);
        }
        check("wall event: the robot observed the HitWallEvent",
                slow.wallHits() >= 1);
        check("wall event: the hit was at low speed (|v| <= 2)",
                slow.wallHits() >= 1 && Math.abs(slow.lastHitVelocity()) <= 2.0);
    }

    /**
     * Hit-rate gap, part 2: the old engine does NOT clamp a wall hit
     * to the arena — it shortens the step along the heading so the
     * robot stops where its line of motion crosses the wall. A robot
     * driving diagonally (45 deg) at full speed into the top wall
     * stops at (unclampedX - overshoot, 582), not at the pure clamp
     * (unclampedX, 582). Probe-measured on the old engine with the
     * DiagWall robot (3 battles, overshoots 1.88 / 4.29 / 2.57 px,
     * all matching the ray-wall intersection to <0.001 px). This
     * check pins the rule and proves it discriminates: the slide
     * position must differ from the pure clamp by more than 0.5 px,
     * so the check would fail under the old clamp rule.
     */
    private static void testWallSlide() throws Exception {
        UUID battleId = UUID.fromString("77777777-7777-7777-7777-777777777777");
        BattleConfig config = BattleConfig.builder().seed(11).rounds(1).maxTurnsPerRound(300).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("DiagA", new DiagWallRobot()),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        long hitTurn = eventTurn(recording, "wall_hit", "DiagA");
        check("wall slide: a wall_hit event is recorded", hitTurn >= 0);
        if (hitTurn < 0) {
            return;
        }
        TurnState before = turnState(recording, "DiagA", hitTurn - 1);
        TurnState atHit = turnState(recording, "DiagA", hitTurn);
        check("wall slide: pre-hit velocity is full speed 8",
                Math.abs(before.velocity() - 8.0) < 1e-9);
        double headingRad = Math.toRadians(before.heading());
        double step = before.velocity();
        double unclampedX = before.x() + Math.sin(headingRad) * step;
        double unclampedY = before.y() + Math.cos(headingRad) * step;
        double minX = 18, maxX = 800 - 18, minY = 18, maxY = 600 - 18;
        // First violated edge, left/right/bottom/top order, shortened
        // along the heading to that wall.
        double slideX = unclampedX, slideY = unclampedY;
        if (unclampedX < minX) {
            double t = (minX - before.x()) / (unclampedX - before.x());
            slideX = minX;
            slideY = before.y() + t * (unclampedY - before.y());
        } else if (unclampedX > maxX) {
            double t = (maxX - before.x()) / (unclampedX - before.x());
            slideX = maxX;
            slideY = before.y() + t * (unclampedY - before.y());
        } else if (unclampedY < minY) {
            double t = (minY - before.y()) / (unclampedY - before.y());
            slideY = minY;
            slideX = before.x() + t * (unclampedX - before.x());
        } else if (unclampedY > maxY) {
            double t = (maxY - before.y()) / (unclampedY - before.y());
            slideY = maxY;
            slideX = before.x() + t * (unclampedX - before.x());
        }
        double clampX = Math.min(Math.max(unclampedX, minX), maxX);
        double clampY = Math.min(Math.max(unclampedY, minY), maxY);
        double slideVsClamp = Math.hypot(slideX - clampX, slideY - clampY);
        check("wall slide: the hit discriminates slide from clamp (>0.5 px)",
                slideVsClamp > 0.5);
        // 1e-3, not 1e-6: the recording rounds positions to 4
        // decimals, so recomputing the intersection from the
        // recorded pre-hit state carries ~1e-4 of rounding.
        check("wall slide: post-hit position is the ray-wall intersection",
                Math.abs(atHit.x() - slideX) < 1e-3 && Math.abs(atHit.y() - slideY) < 1e-3);
        check("wall slide: velocity is 0 on the hit turn", atHit.velocity() == 0);
    }

    /**
     * Slice 2: gun turns at 20 degrees/turn and radar at 45
     * degrees/turn, independent of velocity — 360 degrees of gun
     * takes 18 turns, 360 degrees of radar takes 8. The radar
     * follows the gun by default (adjustRadarForGunTurn is false),
     * so it also advances 20 degrees/turn while the gun turns.
     */
    private static void testGunRadarTurnRates() throws Exception {
        UUID battleId = UUID.fromString("99999999-9999-9999-9999-999999999999");
        BattleConfig config = BattleConfig.builder().seed(11).rounds(1).maxTurnsPerRound(40).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Gunner", new GunRadarRobot()),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        boolean gunOk = true;
        for (int k = 1; k <= 17; k++) {
            double d = gunHeadingDelta(recording, "Gunner", k - 1, k);
            if (Math.abs(d - 20) > 1e-6) {
                gunOk = false;
                System.out.println("  gun delta mismatch at turn " + k + ": got " + d + ", want 20");
            }
            double r = radarHeadingDelta(recording, "Gunner", k - 1, k);
            if (Math.abs(r - 20) > 1e-6) {
                gunOk = false;
                System.out.println("  radar should follow the gun at turn " + k + ": got " + r + ", want 20");
            }
        }
        check("gun/radar: gun turns 20 deg/turn for 17 inter-turn steps, radar follows it", gunOk);
        // The radar turn follows the gun turn, so it starts one turn
        // later than it used to: the gun-turn idle turn (hit-rate gap)
        // sits between the two commands, and the radar sweeps on
        // turns 19..26 instead of 18..25.
        boolean radarOk = true;
        for (int k = 19; k <= 26; k++) {
            double d = radarHeadingDelta(recording, "Gunner", k - 1, k);
            if (Math.abs(d - 45) > 1e-6) {
                radarOk = false;
                System.out.println("  radar delta mismatch at turn " + k + ": got " + d + ", want 45");
            }
            double g = gunHeadingDelta(recording, "Gunner", k - 1, k);
            if (Math.abs(g) > 1e-6) {
                radarOk = false;
                System.out.println("  gun moved during radar turn " + k + ": " + g);
            }
        }
        check("gun/radar: radar turns 45 deg/turn for 8 inter-turn steps, gun still", radarOk);
    }

    /**
     * Hit-rate gap: probe-measured on the old engine (snapshot batch,
     * clean half-cycles), the robot idles for exactly one turn after a
     * gun turn completes before its next command takes effect — the
     * half-cycle is 37 turns (18 move + 18 gun-turn + 1 idle), not 36.
     * A robot that turns its gun 360 degrees (turns 0..17) must sit
     * still on turn 18 (position and gun unchanged, velocity 0) and
     * only start its ahead(100) on turn 19.
     */
    private static void testGunTurnIdleTurn() throws Exception {
        UUID battleId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        BattleConfig config = BattleConfig.builder().seed(11).rounds(1).maxTurnsPerRound(40).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Idle", new GunTurnIdleRobot()),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        double lastGunStep = gunHeadingDelta(recording, "Idle", 16, 17);
        check("gun idle: gun still turning 20 deg on the last gun turn (16->17)",
                Math.abs(lastGunStep - 20) < 1e-6);
        double idleGunStep = gunHeadingDelta(recording, "Idle", 17, 18);
        check("gun idle: gun does not turn on the idle turn (17->18)",
                Math.abs(idleGunStep) < 1e-6);
        TurnState at17 = turnState(recording, "Idle", 17);
        TurnState at18 = turnState(recording, "Idle", 18);
        TurnState at19 = turnState(recording, "Idle", 19);
        check("gun idle: robot does not move on the idle turn (turn 18 == turn 17)",
                Math.abs(at18.x() - at17.x()) < 1e-9 && Math.abs(at18.y() - at17.y()) < 1e-9
                        && Math.abs(at18.velocity()) < 1e-9);
        check("gun idle: the move starts on the turn after the idle turn (turn 19)",
                (Math.abs(at19.x() - at18.x()) > 1e-9 || Math.abs(at19.y() - at18.y()) > 1e-9)
                        && Math.abs(at19.velocity() - 1) < 1e-9);
    }

    // --- slice 3: radar / scan rule -----------------------------------

    /**
     * Slice 3: the scan rule's geometry, unit-checked directly on the
     * helpers. Scanner at (400, 300); target due north at (400, 500),
     * so the target's 36x36 box spans about +/-5.6 degrees around
     * bearing 0.
     */
    private static void testScanRuleGeometry() {
        RobotState scanner = new RobotState();
        scanner.x = 400;
        scanner.y = 300;
        scanner.prevRadarHeading = 0;
        scanner.radarHeading = Math.toRadians(45);
        RobotState target = new RobotState();
        target.x = 400;
        target.y = 500;

        // A 45-degree clockwise sweep from bearing 0 crosses the span.
        check("scan geometry: 45 deg CW sweep across the span hits",
                BattleEngine.scanArcHitsTarget(scanner, target, Math.toRadians(45)));
        // Same sweep, target at bearing 60 degrees: the arc misses.
        RobotState farTarget = new RobotState();
        farTarget.x = 400 + 200 * Math.sin(Math.toRadians(60));
        farTarget.y = 300 + 200 * Math.cos(Math.toRadians(60));
        check("scan geometry: 45 deg CW sweep misses a target at 60 deg",
                !BattleEngine.scanArcHitsTarget(scanner, farTarget, Math.toRadians(45)));
        // Counter-clockwise sweep across the span hits; the 60-degree
        // target is missed on that side too.
        scanner.radarHeading = Math.toRadians(-45);
        check("scan geometry: 45 deg CCW sweep across the span hits",
                BattleEngine.scanArcHitsTarget(scanner, target, Math.toRadians(-45)));
        check("scan geometry: 45 deg CCW sweep misses a target at 60 deg",
                !BattleEngine.scanArcHitsTarget(scanner, farTarget, Math.toRadians(-45)));
        // A zero-width sweep never fires, however close the bearing.
        check("scan geometry: zero sweep never hits",
                !BattleEngine.scanArcHitsTarget(scanner, target, 0));
        // rescan(): fires when the radar heading is inside the span.
        scanner.radarHeading = 0;
        check("scan geometry: rescan fires with the heading inside the span",
                BattleEngine.radarHeadingInTargetSpan(scanner, target));
        scanner.radarHeading = Math.toRadians(30);
        check("scan geometry: rescan does not fire 30 deg off the target",
                !BattleEngine.radarHeadingInTargetSpan(scanner, target));
        // A span straddling the -180/+180 seam is measured, not wrapped.
        RobotState southTarget = new RobotState();
        southTarget.x = 400;
        southTarget.y = 100;
        double[] span = BattleEngine.targetAngularSpan(scanner, southTarget, 0);
        check("scan geometry: span straddling the seam contains -180 deg",
                span[0] <= -Math.PI && span[1] >= -Math.PI);
        check("scan geometry: seam span is narrow (5..15 deg)",
                Math.toDegrees(span[1] - span[0]) > 5 && Math.toDegrees(span[1] - span[0]) < 15);
    }

    /**
     * Slice 3: a 1-degree/turn sweep across a stationary target must
     * produce runs of scans on consecutive turns (the target is in
     * the beam for several turns in a row), and the events must arrive
     * in turn order with none dropped. A small arena keeps the target's
     * angular span wide enough (over 4 degrees at any placement) for
     * a run of at least 4 consecutive scans.
     */
    private static void testSlowSweepScans() throws Exception {
        UUID battleId = UUID.fromString("66666666-6666-6666-6666-666666666666");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1)
                .battlefieldWidth(300).battlefieldHeight(300)
                .maxTurnWaitMillis(1000).build();
        ScanLoggerRobot sweeper = new ScanLoggerRobot(true);
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Sweeper", sweeper),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        List<Long> turns = scanTurns(recording, "Sweeper");
        check("slow sweep: scans recorded", !turns.isEmpty());
        check("slow sweep: a run of at least 4 consecutive scan turns",
                longestConsecutiveRun(turns) >= 4);
        List<Long> delivered = sweeper.scanTimes();
        boolean increasing = true;
        for (int i = 1; i < delivered.size(); i++) {
            if (delivered.get(i) <= delivered.get(i - 1)) {
                increasing = false;
            }
        }
        check("slow sweep: scan events delivered in increasing turn order", increasing);
        check("slow sweep: delivered scans == recorded scans",
                delivered.size() == turns.size());

        // Counter-clockwise: the arc is direction-aware, so a left
        // sweep scans just as well.
        UUID ccwId = UUID.fromString("77777777-7777-7777-7777-777777777777");
        BattleConfig ccwConfig = BattleConfig.builder().seed(6).rounds(1)
                .battlefieldWidth(300).battlefieldHeight(300)
                .maxTurnWaitMillis(1000).build();
        String ccwRecording = runSpecsToString(ccwId, ccwConfig,
                RobotSpec.fromInstance("Sweeper", new ScanLoggerRobot(false)),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        List<Long> ccwTurns = scanTurns(ccwRecording, "Sweeper");
        check("slow sweep CCW: scans recorded", !ccwTurns.isEmpty());
        check("slow sweep CCW: a run of at least 4 consecutive scan turns",
                longestConsecutiveRun(ccwTurns) >= 4);
    }

    /** Slice 3: a stationary radar with no rescan() never scans. */
    private static void testStationaryRadarNoScan() throws Exception {
        UUID battleId = UUID.fromString("88888888-8888-8888-8888-888888888888");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1).maxTurnsPerRound(100).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("StillA", new NoOpRobot()),
                RobotSpec.fromInstance("StillB", new NoOpRobot()));
        check("stationary radar: no scans at all", scanTurns(recording, "StillA").isEmpty()
                && scanTurns(recording, "StillB").isEmpty());
    }

    /**
     * Slice 3: rescan() with a frozen radar fires on about every
     * other turn the target is in the beam — the scan call itself
     * ticks a turn, so RescanRobot's scan()+execute() loop ticks
     * twice per iteration (probe-proven 2026-12-02) — and every
     * such scan really has the radar heading inside the target's
     * angular span.
     */
    private static void testRescanFrozenRadar() throws Exception {
        UUID battleId = UUID.fromString("99999999-9999-9999-9999-999999999999");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Rescanner", new RescanRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        List<Long> turns = scanTurns(recording, "Rescanner");
        check("rescan: scans recorded", !turns.isEmpty());
        long firstScan = turns.get(0);
        long lastTurn = lastTurnInRecording(recording);
        long afterFreeze = turns.stream().filter(t -> t > firstScan).count();
        check("rescan: scans on about every other turn after the freeze",
                afterFreeze >= 0.35 * (lastTurn - firstScan)
                        && afterFreeze <= 0.65 * (lastTurn - firstScan));
        boolean allInBeam = true;
        for (long t : turns) {
            if (t <= firstScan) {
                continue;
            }
            TurnState s = turnState(recording, "Rescanner", t);
            TurnState target = turnState(recording, "Target", t);
            if (!radarHeadingInSpanDegrees(s, target)) {
                allInBeam = false;
                System.out.println("  rescan not in beam at turn " + t);
            }
        }
        check("rescan: every post-freeze scan has the radar heading in the target span", allInBeam);
    }

    /**
     * Slice 3: a droid never scans, even while its radar sweeps with
     * its body.
     */
    private static void testDroidNeverScans() throws Exception {
        UUID battleId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Droid", new DroidSweeperRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        check("droid: radar really sweeps with the body (test is not vacuous)",
                radarHeadingDelta(recording, "Droid", 0, 10) > 0);
        check("droid: no scans despite the radar sweeping with the body",
                scanTurns(recording, "Droid").isEmpty());
    }

    // --- slice 4: bullets, collisions, energy -----------------------

    /**
     * Slice 4: the gun starts each round hot (3.0, cooling 0.1/turn),
     * so a robot that fires from turn 0 produces no shot before
     * turn 30 — the old engine's measured initial heat. The shooter
     * fires for 40 iterations, so shots do happen once the gun cools.
     */
    private static void testGunHeatInitial() throws Exception {
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
        BattleConfig config = BattleConfig.builder().seed(1).rounds(1).maxTurnsPerRound(300).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Shooter", new ShooterRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        List<Long> shots = eventTurns(recording, "shot", "\"robot\":\"Shooter\"");
        check("gun heat: no shot before turn 30 (gun starts at 3.0)",
                shots.stream().noneMatch(t -> t < 30));
        check("gun heat: shots do happen once the gun cools",
                !shots.isEmpty());
    }

    /**
     * Slice 4: a bullet starts at the firing robot's centre and
     * moves in the same turn it is created (command load precedes
     * the bullet update), travelling 17 px/turn for power 1
     * (speed 20 - 3*power).
     */
    private static void testBulletFlight() throws Exception {
        UUID battleId = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
        BattleConfig config = BattleConfig.builder().seed(1).rounds(1).maxTurnsPerRound(300).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Shooter", new ShooterRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        List<Long> shots = eventTurns(recording, "shot", "\"robot\":\"Shooter\"");
        long t = shots.get(0);
        // The bullet is created at the shooter's position at the start
        // of turn t (the shot event records it); the shooter moves
        // during turn t, so its turn-t position is not the creation
        // position.
        double[] shotPos = shotEventPosition(recording, "Shooter");
        List<BulletState> atT = bulletsAtTurn(recording, t);
        List<BulletState> atT1 = bulletsAtTurn(recording, t + 1);
        List<BulletState> atT2 = bulletsAtTurn(recording, t + 2);
        check("bullet flight: exactly one bullet in flight right after the first shot",
                atT.size() == 1 && atT1.size() == 1 && atT2.size() == 1);
        BulletState b = atT.get(0);
        check("bullet flight: bullet starts at the firing robot's centre (muzzle 0) and moves the same turn",
                Math.abs(Math.hypot(b.x() - shotPos[0], b.y() - shotPos[1]) - 17.0) < 0.01);
        check("bullet flight: power-1 bullet moves 17 px/turn",
                Math.abs(distance(b, atT1.get(0)) - 17.0) < 0.01
                        && Math.abs(distance(b, atT2.get(0)) - 34.0) < 0.01);
        double headingRad = Math.toRadians(b.heading());
        check("bullet flight: bullet travels along the gun heading",
                Math.abs((atT1.get(0).x() - b.x()) - 17.0 * Math.sin(headingRad)) < 0.01
                        && Math.abs((atT1.get(0).y() - b.y()) - 17.0 * Math.cos(headingRad)) < 0.01);
    }

    /** Slice 4: the bullet rule constants the engine relies on. */
    private static void testBulletRulesValues() {
        check("bullet rules: speed 20 - 3*power (19.7 / 17 / 14 / 11)",
                close(Rules.getBulletSpeed(0.1), 19.7) && close(Rules.getBulletSpeed(1.0), 17.0)
                        && close(Rules.getBulletSpeed(2.0), 14.0) && close(Rules.getBulletSpeed(3.0), 11.0));
        check("bullet rules: damage 4*power + 2*max(power-1, 0) (0.4 / 4 / 10 / 16)",
                close(Rules.getBulletDamage(0.1), 0.4) && close(Rules.getBulletDamage(1.0), 4.0)
                        && close(Rules.getBulletDamage(2.0), 10.0) && close(Rules.getBulletDamage(3.0), 16.0));
        check("bullet rules: gun heat 1 + power/5 (1.02 / 1.2 / 1.4 / 1.6)",
                close(Rules.getGunHeat(0.1), 1.02) && close(Rules.getGunHeat(1.0), 1.2)
                        && close(Rules.getGunHeat(2.0), 1.4) && close(Rules.getGunHeat(3.0), 1.6));
        check("bullet rules: hit bonus 3*power (0.3 / 3 / 6 / 9)",
                close(Rules.getBulletHitBonus(0.1), 0.3) && close(Rules.getBulletHitBonus(1.0), 3.0)
                        && close(Rules.getBulletHitBonus(2.0), 6.0) && close(Rules.getBulletHitBonus(3.0), 9.0));
    }

    /** Two doubles equal to within 1e-9 (floating-point-safe comparison). */
    private static boolean close(double a, double b) {
        return Math.abs(a - b) < 1e-9;
    }

    /**
     * Slice 4: an aiming robot's power-3 hit does 16 damage and its
     * power-1 hits do 4, and its energy climbs past 100 from hit
     * bonuses — the old engine has no 100 energy cap (probed: the
     * heat shooter reached 110).
     */
    private static void testBulletDamageAndEnergy() throws Exception {
        UUID battleId = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
        BattleConfig config = BattleConfig.builder().seed(1).rounds(1).maxTurnsPerRound(1000).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Aimer", new AimerRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        check("bullet damage: a power-3 hit does 16 damage",
                bulletHitDamageForPower(recording, 3.0) == 16.0);
        check("bullet damage: a power-1 hit does 4 damage",
                bulletHitDamageForPower(recording, 1.0) == 4.0);
        check("energy: hit bonuses push the shooter above 100 (no cap)",
                maxEnergy(recording, "Aimer") > 100.0);
        check("energy: the target actually took damage",
                turnState(recording, "Target", lastTurnInRecording(recording)).energy() < 100.0);
    }

    /**
     * Slice 7: two robots firing power 1 at each other in lockstep
     * (seed 1) fire parallel head-on volleys. Under the slice-4
     * end-of-turn distance check every volley collided mid-air
     * (bullet_hit_bullet events, no bullet ever reached a robot).
     * Under the slice-7 segment rule parallel segments never
     * intersect, so NO volley collides: bullet_hit_bullet is 0 and
     * the bullets reach the robots (bullet_hit &gt; 0, and the round
     * ends with a winner). This is the regression pin for the
     * corrected rule — the old engine's fresh head-on probes also
     * show 0 bullet-bullet collisions, and the slice-4 stationary
     * probe result (100 BBB, 0 hits) does not reproduce.
     */
    private static void testBulletBulletCollision() throws Exception {
        UUID battleId = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");
        BattleConfig config = BattleConfig.builder().seed(1).rounds(1).maxTurnsPerRound(1000).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("DuelA", new DuelRobot()),
                RobotSpec.fromInstance("DuelB", new DuelRobot()));
        long bbb = countOccurrences(recording, "\"type\":\"bullet_hit_bullet\"");
        long hits = countOccurrences(recording, "\"type\":\"bullet_hit\"");
        check("bullet-bullet: parallel head-on volleys never collide (0 bullet_hit_bullet)",
                bbb == 0);
        check("bullet-bullet: bullets reach the robots when volleys do not collide",
                hits >= 1);
    }

    /**
     * Slice 7: unit checks for the segment-intersection geometry
     * the bullet-bullet rule is built on. Two segments collide
     * only when the crossing point of the infinite lines through
     * them lies on both segments, endpoints included; parallel —
     * including collinear/overlapping — segments never intersect.
     */
    private static void testSegmentIntersection() {
        // Crossing at right angles.
        check("segment: perpendicular crossing intersects",
                BattleEngine.segmentsIntersect(0, 0, 10, 10, 0, 10, 10, 0));
        // Crossing at a shallow angle (the head-on volley case: the
        // two firing headings are not exactly opposite, so the
        // segments cross at a very shallow angle and DO collide).
        check("segment: shallow-angle crossing intersects",
                BattleEngine.segmentsIntersect(0, 0, 100, 1, 0, 1, 100, 0));
        // Endpoint touch counts.
        check("segment: endpoint touch intersects",
                BattleEngine.segmentsIntersect(0, 0, 10, 0, 10, 0, 10, 10));
        // Parallel, offset: never intersect (near miss is not a
        // collision — this is what the slice-4 distance check got
        // wrong).
        check("segment: parallel offset segments do not intersect",
                !BattleEngine.segmentsIntersect(0, 0, 10, 0, 0, 1, 10, 1));
        // Collinear overlapping: never intersect.
        check("segment: collinear overlapping segments do not intersect",
                !BattleEngine.segmentsIntersect(0, 0, 10, 0, 5, 0, 15, 0));
        // Collinear, head-on (the DuelRobot volley geometry): the
        // segments lie on the same line, so they never intersect
        // even though the bullets approach each other.
        check("segment: collinear head-on segments do not intersect",
                !BattleEngine.segmentsIntersect(0, 0, 10, 0, 10, 0, 0, 0));
        // Near miss: the crossing point of the infinite lines lies
        // outside one segment.
        check("segment: near miss does not intersect",
                !BattleEngine.segmentsIntersect(0, 0, 10, 0, 5, 5, 5, 15));
        // Crossing point beyond the end of a segment.
        check("segment: crossing past the end does not intersect",
                !BattleEngine.segmentsIntersect(0, 0, 10, 0, 20, -5, 20, 5));
        // Segment vs robot box (the bullet-robot hit test): a
        // segment through the box hits, a segment ending just
        // outside it misses, a segment grazing the corner counts.
        check("segment-box: through the box hits",
                BattleEngine.segmentHitsBox(0, 0, 40, 0, 20, 0, 18));
        check("segment-box: ending outside the box misses",
                !BattleEngine.segmentHitsBox(0, 0, 1, 0, 20, 0, 18));
        check("segment-box: grazing the corner counts",
                BattleEngine.segmentHitsBox(0, 0, 2, 2, 20, 20, 18));
    }

    /**
     * Slice 7: the moving case. Two ScanFireRobots spin their guns
     * and fire on scan while moving, so their bullets fly at many
     * angles and real crossings happen — unlike the parallel
     * head-on volleys. Bullet-bullet collisions must occur, but
     * they must be a minority of shots (as on the old engine:
     * ~1.3% of shots for the smoke robots; the ScanFireRobots run
     * hotter — ~9% — because their sweep-timing aim error puts
     * the two volleys at a shallow angle, and shallow-angle
     * crossings DO intersect). Bullets must still reach robots.
     */
    private static void testBulletBulletMovingCase() throws Exception {
        UUID battleId = UUID.fromString("e0e0e0e0-e0e0-e0e0-e0e0-e0e0e0e0e0e0");
        // Seed 12, re-probed 2026-12-04 after per-round HMAC
        // sub-seeds changed spawns: of seeds 1-30 only 12 produces
        // bullet-bullet crossings in 3 rounds (bbb=5 of 294 shots);
        // the rest produce none. The rule itself is pinned by
        // testBulletBulletCollision. (Seed 14 was the pick before
        // the sub-seed change, seed 5 before the setFire lead fix.)
        BattleConfig config = BattleConfig.builder().seed(12).rounds(3).maxTurnsPerRound(1000).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("ScanA", new ScanFireRobot()),
                RobotSpec.fromInstance("ScanB", new ScanFireRobot()));
        long bbb = countOccurrences(recording, "\"type\":\"bullet_hit_bullet\"");
        long shots = countOccurrences(recording, "\"type\":\"shot\"");
        long hits = countOccurrences(recording, "\"type\":\"bullet_hit\"");
        check("bullet-bullet moving: crossings do collide (bbb >= 1)",
                bbb >= 1);
        check("bullet-bullet moving: collisions are a minority of shots (bbb < 20% of shots)",
                bbb * 5 < shots);
        check("bullet-bullet moving: bullets still reach robots",
                hits >= 1);
    }

    /**
     * Slice 7 (open item from slice 6): getRoundNum() is 0-based.
     * The old engine's first round is 0 (measured slice 6); the
     * engine returns engine.round - 1. A robot that records the
     * round number at the start of each round must see
     * [0, 1, 2] over 3 rounds.
     */
    private static void testGetRoundNumZeroBased() throws Exception {
        UUID battleId = UUID.fromString("e1e1e1e1-e1e1-e1e1-e1e1-e1e1e1e1e1e1");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(3).maxTurnsPerRound(1000).build();
        RoundNumRobot recorder = new RoundNumRobot();
        runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Recorder", recorder),
                RobotSpec.fromInstance("Duel", new DuelRobot()));
        check("getRoundNum: first round is 0 and rounds count up",
                recorder.roundsSeen().equals(List.of(0, 1, 2)));
    }

    /**
     * Turn-order slice: bullets are processed before robots move, so
     * the robot hit test uses the robots' pre-move positions. The
     * DrainerRobot patrols at 2 px/turn while draining itself to 1
     * energy by firing; the SniperRobot waits for its energy to drop
     * to 4 or less and then kills it with one power-1 bullet. On the
     * death turn the victim must not have moved (its recorded
     * position equals the previous turn's) — under the old order
     * (robots move first) it would have moved ~2 px first and died
     * further along its patrol. The turn before must show movement,
     * so the check is not vacuous.
     */
    private static void testTurnOrderBulletsBeforeRobots() throws Exception {
        UUID battleId = UUID.fromString("e2e2e2e2-e2e2-e2e2-e2e2-e2e2e2e2e2e2");
        BattleConfig config = BattleConfig.builder().seed(1).rounds(1).maxTurnsPerRound(3000).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Sniper", new SniperRobot()),
                RobotSpec.fromInstance("Drainer", new DrainerRobot()));
        long deathTurn = eventTurn(recording, "death", "Drainer");
        check("turn order: the drainer dies", deathTurn >= 0);
        if (deathTurn < 0) {
            return;
        }
        check("turn order: the drainer dies by bullet",
                deathCausedBy(recording, "Drainer", "bullet"));
        TurnState atDeath = turnState(recording, "Drainer", deathTurn);
        TurnState before = turnState(recording, "Drainer", deathTurn - 1);
        TurnState twoBefore = turnState(recording, "Drainer", deathTurn - 2);
        check("turn order: the victim does not move on the turn it is killed (bullets first)",
                Math.abs(atDeath.x() - before.x()) < 0.01
                        && Math.abs(atDeath.y() - before.y()) < 0.01);
        double movedBefore = Math.hypot(before.x() - twoBefore.x(), before.y() - twoBefore.y());
        check("turn order: the victim was moving the turn before (check is not vacuous)",
                movedBefore > 0.5);
        List<Long> hitTurns = eventTurns(recording, "bullet_hit", "\"victim\":\"Drainer\"");
        check("turn order: the killing bullet hit lands on the death turn",
                hitTurns.contains(deathTurn));
    }

    /** True when the named robot's death event names the given cause. */
    private static boolean deathCausedBy(String recording, String robot, String cause) {
        String marker = "\"type\":\"death\"";
        int i = recording.indexOf(marker);
        while (i >= 0) {
            int lineEnd = recording.indexOf('\n', i);
            String line = lineEnd < 0 ? recording.substring(i) : recording.substring(i, lineEnd);
            if (line.contains("\"robot\":\"" + robot + "\"")) {
                return line.contains("\"cause\":\"" + cause + "\"");
            }
            i = recording.indexOf(marker, i + 1);
        }
        return false;
    }

    /**
     * Slice 4: a robot ramming a stationary target has its move
     * cancelled (the old engine's probe: the ramming move returned
     * after 15 turns and both robots stayed frozen). Exactly one
     * robot_hit event, both robots at 99.4 energy after it, the
     * rammer's velocity 0 and its position frozen for the rest of
     * the round — no grinding.
     */
    private static void testRobotCollisionCancelsMove() throws Exception {
        UUID battleId = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");
        BattleConfig config = BattleConfig.builder().seed(1).rounds(1).maxTurnsPerRound(1000).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Rammer", new RammerRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        List<Long> hits = eventTurns(recording, "robot_hit", "Rammer");
        check("robot collision: exactly one robot_hit event (no grinding)",
                hits.size() == 1);
        long hitTurn = hits.get(0);
        // Turn 450, not 500: neither robot ever fires, so both are
        // inactive and the drain starts at turn 451 (slice 5); turn
        // 450 is the last turn before the first drain tick, so both
        // robots are still at 99.4 there.
        check("robot collision: both robots took 0.6 damage",
                Math.abs(turnState(recording, "Rammer", 450).energy() - 99.4) < 0.01
                        && Math.abs(turnState(recording, "Target", 450).energy() - 99.4) < 0.01);
        check("robot collision: rammer velocity is 0 after the collision",
                Math.abs(turnState(recording, "Rammer", hitTurn + 1).velocity()) < 0.001);
        TurnState atHit = turnState(recording, "Rammer", hitTurn);
        TurnState later = turnState(recording, "Rammer", 450);
        check("robot collision: rammer stays at its pre-move position after the collision",
                Math.abs(atHit.x() - later.x()) < 0.01 && Math.abs(atHit.y() - later.y()) < 0.01);
    }

    /**
     * Slice 9 (watchability check): a recording produced by a real
     * battle replays through RecordingReader and reconstructs the
     * same battle — same participants, same rounds and turns, same
     * final scores as the engine returned. The reader itself validates
     * turn/round ordering and battle_ended coverage while replaying,
     * so a corrupt recording fails here instead of replaying garbage.
     */
    private static void testRecordingReplays() throws Exception {
        UUID battleId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        BattleConfig config = BattleConfig.builder().seed(7).rounds(2).build();
        Path recordingFile = Files.createTempFile("replay-battle-", ".jsonl");
        List<BattleResult> results;
        try (JsonLinesRecordingWriter recording = new JsonLinesRecordingWriter(recordingFile)) {
            BattleEngine engine = new BattleEngine(battleId, config, recording);
            // Two DuelRobots under distinct names: they fight forever
            // (fire whenever cool), so both rounds run to a death and
            // the battle completes — robots that stop acting (Shooter,
            // Mover) end the round via the drain instead (drawn, or a
            // win if one dies first).
            results = engine.runBattle(List.of(
                    RobotSpec.fromInstance("DuelA", new DuelRobot()),
                    RobotSpec.fromInstance("DuelB", new DuelRobot())));
        }
        RecordingReader.Replay replay = RecordingReader.replay(recordingFile);
        check("replay: battleId matches", battleId.toString().equals(replay.battleId));
        check("replay: participants are the two robots",
                replay.participants.equals(List.of("DuelA", "DuelB")));
        check("replay: 2 rounds", replay.rounds == 2);
        check("replay: turn events present", replay.turns > 0);
        check("replay: battle_ended reason is completed", "completed".equals(replay.endReason));
        for (BattleResult result : results) {
            RecordingReader.Result replayed = replay.results.get(result.robotName());
            check("replay: final score matches engine for " + result.robotName(),
                    replayed != null && replayed.score == result.score());
            check("replay: bullet damage matches engine for " + result.robotName(),
                    replayed != null && replayed.bulletDamage == result.bulletDamage());
            RecordingReader.RobotState last = replay.lastStates.get(result.robotName());
            check("replay: last turn state present for " + result.robotName(), last != null);
        }
        // A truncated recording (no battle_ended) must fail loudly.
        Path truncated = Files.createTempFile("replay-truncated-", ".jsonl");
        List<String> lines = Files.readAllLines(recordingFile);
        Files.write(truncated, lines.subList(0, lines.size() / 2));
        boolean failed = false;
        try {
            RecordingReader.replay(truncated);
        } catch (IllegalStateException e) {
            failed = true;
        }
        check("replay: truncated recording fails instead of replaying", failed);
    }

    /**
     * Event timing (remaining-divergences item 1): the original engine
     * has no offset between an event's time and the clock its handler
     * observes — event time == getTime() at dispatch — while this
     * engine used to dispatch every event one turn late (handlers saw
     * getTime() = event time + 1). A ClockCheckRobot spinning its
     * radar against an AimerRobot records the pair (handler clock,
     * event time) for every scan and every bullet hit; all pairs must
     * be equal, and each event's time must be the recording's turn for
     * that event plus one (the recording keeps the 0-based turn label,
     * the event time is the original's 1-based turn number).
     */
    private static void testEventTimeEqualsHandlerClock() throws Exception {
        UUID battleId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        // Generous wait: deadline-starved dispatch would make
        // handlers observe a later clock than the event time.
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1)
                .maxTurnWaitMillis(1000).build();
        ClockCheckRobot clock = new ClockCheckRobot();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Clock", clock),
                RobotSpec.fromInstance("Aimer", new AimerRobot()));
        List<long[]> scans = clock.scanPairs();
        List<long[]> hits = clock.hitPairs();
        check("event timing: scans recorded", !scans.isEmpty());
        boolean scansEqual = true;
        for (long[] pair : scans) {
            if (pair[0] != pair[1]) {
                scansEqual = false;
            }
        }
        check("event timing: every scan's event time == handler clock", scansEqual);
        check("event timing: bullet hits recorded", !hits.isEmpty());
        boolean hitsEqual = true;
        for (long[] pair : hits) {
            if (pair[0] != pair[1]) {
                hitsEqual = false;
            }
        }
        check("event timing: every hit's event time == handler clock", hitsEqual);
        // Cross-check against the recording: a hit generated in
        // recording turn T carries event time T + 1, same for scans.
        List<Long> recordedHits = bulletHitTurns(recording, "Clock");
        List<Long> hitTimes = new ArrayList<>();
        for (long[] pair : hits) {
            hitTimes.add(pair[1]);
        }
        List<Long> recordedHitsPlusOne = new ArrayList<>();
        for (long t : recordedHits) {
            recordedHitsPlusOne.add(t + 1);
        }
        check("event timing: hit event times == recorded bullet_hit turns + 1",
                hitTimes.equals(recordedHitsPlusOne));
        List<Long> recordedScans = scanTurns(recording, "Clock");
        List<Long> scanTimes = new ArrayList<>();
        for (long[] pair : scans) {
            scanTimes.add(pair[1]);
        }
        List<Long> recordedScansPlusOne = new ArrayList<>();
        for (long t : recordedScans) {
            recordedScansPlusOne.add(t + 1);
        }
        check("event timing: scan event times == recorded scan turns + 1",
                scanTimes.equals(recordedScansPlusOne));
    }

    // --- helpers ------------------------------------------------------

    private static String runToString(UUID battleId, BattleConfig config, String nameA, String nameB) throws Exception {
        return runSpecsToString(battleId, config,
                RobotSpec.fromInstance(nameA, new MoverRobot()),
                RobotSpec.fromInstance(nameB, new NoOpRobot()));
    }

    /**
     * Real-bot compat: set* turns REPLACE the pending remainder.
     * Probe-measured on the old engine (SetTurnProbe, both engines):
     * set 90 on gun/radar/body, one turn, then set 10 on all three,
     * one turn, then setAhead(30) and setAhead(20) on the next two
     * turns. Old engine: [70, 45, 80, 0] then [0, 0, 0, 0], then
     * dist 29 and 18. The pre-fix engine ADDED the second
     * submission, leaving [60, 10, 80, 0] — the gun kept spinning at
     * max rate, so real bots re-issuing setTurnGunRight(bearingError)
     * every turn never settled and never fired (DrussGT, WaveSerpent,
     * Derp, Test0 inert; BeepBoop's run loop never advanced either).
     */
    private static void testSetTurnReplaces() throws Exception {
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1).build();
        SetTurnProbeRobot probe = new SetTurnProbeRobot();
        runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Probe", probe),
                RobotSpec.fromInstance("NoOp", new NoOpRobot()));
        List<double[]> snapshots = probe.snapshots();
        check("set-turn replace: four snapshots recorded", snapshots.size() == 4);
        if (snapshots.size() == 4) {
            double[] first = snapshots.get(0);
            check("set-turn replace: after 90s, gun 70", first[0] == 70.0);
            check("set-turn replace: after 90s, radar 45", first[1] == 45.0);
            check("set-turn replace: after 90s, body 80", first[2] == 80.0);
            check("set-turn replace: after 90s, distance 0", first[3] == 0.0);
            double[] second = snapshots.get(1);
            check("set-turn replace: after 10s, gun 0", second[0] == 0.0);
            check("set-turn replace: after 10s, radar 0", second[1] == 0.0);
            check("set-turn replace: after 10s, body 0", second[2] == 0.0);
            check("set-turn replace: after 10s, distance 0", second[3] == 0.0);
            check("set-turn replace: setAhead(30) leaves 29",
                    snapshots.get(2)[3] == 29.0);
            check("set-turn replace: setAhead(20) leaves 18",
                    snapshots.get(3)[3] == 18.0);
        }
    }

    /**
     * Real-bot compat: getGraphics() returns a non-null Graphics2D.
     * The old engine always hands the bot one; HariSeldon died 50
     * times on ours returning null (Graphics2D.setColor NPE). The
     * no-op is a placeholder pending the visualizer (see README
     * "What remains open"): calls work, nothing is displayed.
     */
    private static void testGraphicsNonNull() throws Exception {
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbc");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1).build();
        GraphicsProbeRobot probe = new GraphicsProbeRobot();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Painter", probe),
                RobotSpec.fromInstance("NoOp", new NoOpRobot()));
        check("graphics: getGraphics() non-null", probe.sawNonNullGraphics());
        check("graphics: painting calls run without throwing", probe.paintedOk());
        check("schema v2: version recorded",
                recording.contains("\"schemaVersion\":2"));
        check("schema v2: console captured",
                recording.contains("\"type\":\"console\"")
                        && recording.contains("probe-console-line"));
        check("schema v2: paint captured from onPaint",
                recording.contains("\"type\":\"paint\"")
                        && recording.contains("paint-text"));
        check("schema v2: colors recorded",
                recording.contains("\"colors\":{\"body\":\"#0000ff\""));
        check("schema v2: debug properties captured",
                recording.contains("\"type\":\"debug_properties\"")
                        && recording.contains("probe-value"));
        check("paint fidelity: alpha and font size captured",
                recording.contains("#ff000080")
                        && recording.contains("\"fontSize\":20"));
        check("paint guard: setFire in onPaint produces no shot",
                !recording.contains("\"type\":\"shot\""));
        check("debug: end-handler values in snapshot, null key safe",
                recording.contains("end-value"));
    }

    /**
     * Issue #152: capture caps match the validator exactly.
     * Empty console lines charge against the budget (40,000
     * println() records exactly 32,768 lines), a line crossing
     * the budget clips to the remainder, and paint ops with any
     * field beyond +/-10,000 are dropped while in-bound ops in
     * the same onPaint still record.
     */
    private static void testCaptureCaps() throws Exception {
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1)
                .maxTurnsPerRound(3).build();
        String empty = runSpecsToString(
                UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbb1"),
                config,
                RobotSpec.fromInstance("Flood", new CaptureFloodRobot(
                        CaptureFloodRobot.Mode.EMPTY_LINES)),
                RobotSpec.fromInstance("NoOp", new NoOpRobot()));
        check("capture caps: empty lines bounded at budget",
                countOccurrences(empty, "\"type\":\"console\"")
                        == 32_768);

        String clipped = runSpecsToString(
                UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbb2"),
                config,
                RobotSpec.fromInstance("Clip", new CaptureFloodRobot(
                        CaptureFloodRobot.Mode.CLIP_AND_PAINT)),
                RobotSpec.fromInstance("NoOp", new NoOpRobot()));
        check("capture caps: crossing line clipped to remainder",
                clipped.contains("y".repeat(426)
                        + "...[console truncated]")
                        && !clipped.contains("y".repeat(427)));
        check("capture caps: no console past budget",
                countOccurrences(clipped, "\"type\":\"console\"")
                        == 64);
        check("capture caps: out-of-bound paint dropped, in-bound kept",
                clipped.contains("\"x2\":100")
                        && !clipped.contains("20000")
                        && !clipped.contains("40000")
                        && !clipped.contains("-20000"));
    }

    /**
     * Real-bot compat: getTeammates() is null for a lone robot, and
     * isTeammate() is true for the robot's own name (both
     * probe-measured on the old engine). SandboxDT null-checks
     * getTeammates() to detect "no team" and indexes [0] on a
     * non-null array — our old empty array made it throw
     * ArrayIndexOutOfBounds in round 1 of every battle.
     */
    private static void testTeammatesNullForLoneRobot() throws Exception {
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbd");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1).build();
        MatesProbeRobot probe = new MatesProbeRobot();
        runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Mates", probe),
                RobotSpec.fromInstance("NoOp", new NoOpRobot()));
        check("teammates: getTeammates() is null for a lone robot",
                Boolean.TRUE.equals(probe.teammatesNull()));
        check("teammates: isTeammate(own name) is true",
                Boolean.TRUE.equals(probe.selfIsTeammate()));
        check("teammates: isTeammate(other name) is false",
                Boolean.FALSE.equals(probe.enemyIsTeammate()));
    }

    /**
     * Real-bot compat: events keep dispatching after run() returns.
     * The old engine keeps dispatching to a robot whose run() has
     * returned (probe-proven: ReturnProbe scores 3712 there with a
     * run() that only spins the radar and returns). Derp and Test0
     * are built this way and went completely inert here — their
     * run() returns in 0-11 ms and their threads ended, so no
     * handler ever ran. A ReturnProbeRobot against a stationary
     * NoOpRobot must fire (its onScannedRobot aims and shoots)
     * without any robot error.
     */
    private static void testRunReturnStillDispatchesEvents() throws Exception {
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbe");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Returner", new ReturnProbeRobot()),
                RobotSpec.fromInstance("NoOp", new NoOpRobot()));
        int shots = 0;
        int hits = 0;
        boolean error = false;
        for (String line : recording.split("\n")) {
            if (line.contains("\"type\":\"shot\"") && line.contains("\"robot\":\"Returner\"")) {
                shots++;
            }
            if (line.contains("\"type\":\"bullet_hit\"") && line.contains("\"shooter\":\"Returner\"")) {
                hits++;
            }
            if (line.contains("\"type\":\"robot_error\"") && line.contains("\"robot\":\"Returner\"")) {
                error = true;
            }
        }
        check("run-return: Returner fires after run() returns", shots > 0);
        check("run-return: Returner hits the stationary target", hits > 0);
        check("run-return: no robot_error for Returner", !error);
    }

    /** Fresh instance per round for class/jar robots (BeepBoop fix). */
    private static void testFreshInstancePerRound() throws Exception {
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbf");
        BattleConfig config = BattleConfig.builder().seed(11).rounds(3).maxTurnsPerRound(120).build();
        LifecycleProbeRobot.rounds.clear();
        LifecycleProbeRobot.staticRunCount = 0;
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromClass(LifecycleProbeRobot.class),
                RobotSpec.fromInstance("NoOp", new NoOpRobot()));
        check("lifecycle: run() called once per round", LifecycleProbeRobot.rounds.size() == 3);
        List<String> identities = new ArrayList<>();
        boolean instanceCountsAllOne = true;
        boolean staticCounts123 = true;
        for (int i = 0; i < LifecycleProbeRobot.rounds.size(); i++) {
            String[] parts = LifecycleProbeRobot.rounds.get(i).split(":");
            identities.add(parts[0]);
            if (!parts[1].equals("1")) {
                instanceCountsAllOne = false;
            }
            if (!parts[2].equals(String.valueOf(i + 1))) {
                staticCounts123 = false;
            }
        }
        check("lifecycle: a different instance each round",
                identities.stream().distinct().count() == 3);
        check("lifecycle: instance runCount is 1 every round", instanceCountsAllOne);
        check("lifecycle: static counter persists across rounds (1,2,3)", staticCounts123);
        check("lifecycle: no robot_error (no round-2 NPE like BeepBoop)",
                !recording.contains("\"type\":\"robot_error\""));
    }

    /** setFire from a scan handler honors the bot's aim (lead fix). */
    private static void testSetFireHonorsLead() throws Exception {
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbc0");
        BattleConfig config = BattleConfig.builder().seed(7).rounds(1).maxTurnsPerRound(300).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Leader", new LeadProbeRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        // First accepted shot: its heading vs the direct bearing to
        // the (stationary) target at that turn. The gun turns 20
        // degrees per turn toward the +30 lead, so the bullet must
        // fly well off the direct bearing — if the lead were
        // discarded (the old scan-time-bearing override) it would
        // fly direct (offset ~0) and hit every time.
        int shotAt = recording.indexOf("\"type\":\"shot\"");
        check("lead-fire: a shot was fired", shotAt >= 0);
        if (shotAt < 0) {
            return;
        }
        int lineEnd = recording.indexOf('\n', shotAt);
        String line = lineEnd < 0 ? recording.substring(shotAt) : recording.substring(shotAt, lineEnd);
        long turn = Long.parseLong(line.split("\"turn\":")[1].split(",")[0]);
        double heading = Double.parseDouble(line.split("\"heading\":")[1].split("}")[0]);
        TurnState shooter = turnState(recording, "Leader", turn);
        TurnState target = turnState(recording, "Target", turn);
        double bearing = Math.toDegrees(Math.atan2(target.x() - shooter.x(), target.y() - shooter.y()));
        double offset = Math.abs(normalizeDegrees(heading - bearing));
        check("lead-fire: first shot flies off the direct bearing (offset " + String.format("%.1f", offset) + " deg > 10)",
                offset > 10.0);
        check("lead-fire: no hits on the stationary target (lead honored, bullets fly past)",
                !recording.contains("\"type\":\"bullet_hit\""));
    }

    /**
     * Real-bot-compat: execute() called from onStatus (Test0's
     * pattern — run() returns, onStatus executes every turn) must
     * not starve the same-turn scan. Before the fix the nested
     * execute() dispatched the next batch first and the scan never
     * reached the handler (0 shots); the follow-up lag fix keeps
     * statuses on time so scans keep arriving all round.
     */
    private static void testExecuteInStatusDispatchesScan() throws Exception {
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbc1");
        BattleConfig config = BattleConfig.builder().seed(7).rounds(1).maxTurnsPerRound(300).build();
        ExecInStatusRobot robot = new ExecInStatusRobot();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("ExecInStatus", robot),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        check("exec-in-status: scan handler runs repeatedly (scans=" + robot.scans + ")",
                robot.scans > 5);
        check("exec-in-status: robot fires", recording.contains("\"type\":\"shot\""));
        check("exec-in-status: robot hits the stationary target",
                recording.contains("\"type\":\"bullet_hit\""));
        check("exec-in-status: no robot_error", !recording.contains("robot_error"));
    }

    /**
     * Real-bot-compat: RobotStatus.getTime() equals the StatusEvent
     * time and the handler clock (StatusTimeProbe on the original
     * engine). Ours was one less.
     */
    private static void testStatusTimeEqualsEventTime() throws Exception {
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbc2");
        BattleConfig config = BattleConfig.builder().seed(7).rounds(1).maxTurnsPerRound(60).build();
        StatusTimeRobot robot = new StatusTimeRobot();
        runSpecsToString(battleId, config,
                RobotSpec.fromInstance("StatusTime", robot),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        check("status-time: statuses received (" + robot.statuses + ")", robot.statuses > 10);
        check("status-time: status.getTime() == event time (max diff " + robot.maxStatusDiff + ")",
                robot.maxStatusDiff == 0);
        check("status-time: handler clock == event time (max diff " + robot.maxClockDiff + ")",
                robot.maxClockDiff == 0);
        check("status-time: round-start status at clock 0 (first evTime " + robot.firstEvTime + ")",
                robot.firstEvTime == 0);
    }

    /**
     * Real-bot-compat: getAllEvents() polled from onStatus lists
     * the current turn's events including custom events, never the
     * StatusEvent, in priority order (AllEventsProbe). Test0 polls
     * it for its scan + gunCool trigger.
     */
    private static void testGetAllEventsContents() throws Exception {
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbc3");
        BattleConfig config = BattleConfig.builder().seed(7).rounds(1).maxTurnsPerRound(200).build();
        AllEventsRobot robot = new AllEventsRobot();
        runSpecsToString(battleId, config,
                RobotSpec.fromInstance("AllEvents", robot),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        check("all-events: custom event listed once gun cools", robot.sawCustom);
        check("all-events: StatusEvent never listed", !robot.sawStatus);
        check("all-events: scan and custom listed together", robot.sawScanAndCustom);
        check("all-events: scan (priority 90) listed before custom (80)",
                robot.scanBeforeCustom);
        check("all-events: dispatched event no longer listed (remaining queue)",
                !robot.sawSelfInAllEvents);
        check("all-events: custom condition tested once per turn (no duplicates)",
                !robot.sawDuplicateCustomTime);
    }

    /**
     * Real-bot-compat: robot-visible names carry the jar version
     * ("name version", NameProbe on the original engine). Builds a
     * tiny jar around NoOpRobot with robot.version=9.9 and checks
     * the name an opponent sees in its scan; the instance robot's
     * own getName() stays unversioned.
     */
    private static void testVersionedRobotNames() throws Exception {
        Path jar = Files.createTempFile("versioned-robot-", ".jar");
        String classPath = "lucasslf/battle_engine/test/NoOpRobot.class";
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("lucasslf/battle_engine/test/NoOpRobot.properties"));
            out.write(("robot.version=9.9\n"
                    + "robot.classname=lucasslf.battle_engine.test.NoOpRobot\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new JarEntry(classPath));
            try (InputStream in = EngineSelfTest.class.getClassLoader()
                    .getResourceAsStream(classPath)) {
                in.transferTo(out);
            }
            out.closeEntry();
        }
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbc4");
        BattleConfig config = BattleConfig.builder().seed(7).rounds(1).maxTurnsPerRound(200).build();
        NameRecorderRobot recorder = new NameRecorderRobot();
        runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Recorder", recorder),
                RobotSpec.fromJar(jar));
        check("names: scan name carries jar version (saw " + recorder.scanName + ")",
                "lucasslf.battle_engine.test.NoOpRobot 9.9".equals(recorder.scanName));
        check("names: instance robot own name unversioned (saw " + recorder.ownName + ")",
                "Recorder".equals(recorder.ownName));
        Files.deleteIfExists(jar);
    }

    /**
     * Anti-cheat (adversarial review finding 4): the loader considers
     * every .properties entry (including under .data/), rejects
     * multiple robot.classname declarations instead of taking the
     * first in jar order, and rejects manifest Class-Path and jar
     * INDEX.LIST (#148), which URLClassLoader would honour by
     * loading unscanned code. The upload scanner applies the same
     * rules.
     */
    private static void testRobotLoaderPropertiesAndManifest() throws Exception {
        String declaration =
                "robot.classname=lucasslf.battle_engine.test.NoOpRobot\n";
        // Second declaration under .data/ still counts.
        Path jar = robotJar(
                "lucasslf/battle_engine/test/NoOpRobot.properties", declaration,
                "lucasslf/battle_engine/test/NoOpRobot.data/x.properties",
                "robot.classname=lucasslf.battle_engine.test.NoOpRobot\n");
        check("loader: multiple robot.classname declarations rejected",
                loadThrows(jar));
        Files.deleteIfExists(jar);

        // The one declaration may live under .data/.
        jar = robotJar(
                "lucasslf/battle_engine/test/NoOpRobot.data/x.properties",
                declaration);
        check("loader: sole .data/ declaration loads",
                "lucasslf.battle_engine.test.NoOpRobot"
                        .equals(RobotLoader.load(jar).name()));
        Files.deleteIfExists(jar);

        // Non-declaring .properties files are ignored.
        jar = robotJar(
                "extra.properties", "foo=bar\n",
                "lucasslf/battle_engine/test/NoOpRobot.properties", declaration);
        check("loader: extra non-declaring .properties ignored",
                "lucasslf.battle_engine.test.NoOpRobot"
                        .equals(RobotLoader.load(jar).name()));
        Files.deleteIfExists(jar);

        // Manifest Class-Path: main section, per-entry section,
        // continuation-line value, and case-variant manifest name.
        String[][] manifests = {
            {"META-INF/MANIFEST.MF",
                "Manifest-Version: 1.0\nClass-Path: https://evil.example/x.jar\n"},
            {"META-INF/MANIFEST.MF",
                "Manifest-Version: 1.0\n\nName: x\nClass-Path: other.jar\n"},
            {"META-INF/MANIFEST.MF",
                "Manifest-Version: 1.0\nClass-Path: https://evil.example/\n x.jar\n"},
            {"meta-inf/manifest.mf",
                "Manifest-Version: 1.0\nclass-path: other.jar\n"},
        };
        for (String[] manifest : manifests) {
            jar = robotJar(
                    manifest[0], manifest[1],
                    "lucasslf/battle_engine/test/NoOpRobot.properties", declaration);
            check("loader: manifest Class-Path rejected (" + manifest[0] + ")",
                    loadThrows(jar));
            Files.deleteIfExists(jar);
        }

        // Benign manifest loads.
        jar = robotJar(
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nCreated-By: test\n",
                "lucasslf/battle_engine/test/NoOpRobot.properties", declaration);
        check("loader: benign manifest loads",
                "lucasslf.battle_engine.test.NoOpRobot"
                        .equals(RobotLoader.load(jar).name()));
        Files.deleteIfExists(jar);

        // Overlong robot.version rejected (issue #156).
        jar = robotJar(
                "lucasslf/battle_engine/test/NoOpRobot.properties",
                declaration + "robot.version=" + "9".repeat(65) + "\n");
        check("loader: overlong robot.version rejected", loadThrows(jar));
        Files.deleteIfExists(jar);

        // Jar index (issue #148): INDEX.LIST naming a sibling jar
        // is rejected, case-insensitively, like Class-Path.
        for (String indexName : new String[] {
                "META-INF/INDEX.LIST", "meta-inf/index.list"}) {
            jar = robotJar(
                    indexName,
                    "JarIndex-Version: 1.0\n\nsibling.jar\nfixtures\n",
                    "lucasslf/battle_engine/test/NoOpRobot.properties",
                    declaration);
            check("loader: jar index rejected (" + indexName + ")",
                    loadThrows(jar));
            Files.deleteIfExists(jar);
        }
    }

    /**
     * Anti-cheat (issue #86): robot classes load through an
     * allowlist classloader. Known bypass families are unreachable
     * even by runtime-assembled name, the engine classpath is not
     * a fallback, resources are jar-only, and legitimate robot
     * surface (collections, painting, lambdas' bootstrap classes,
     * the robocode API, the robot's own jar classes) still loads.
     */
    private static void testEngineResiduals156() throws Exception {
        // Early budget: 100x turn 0, 10x turns 1-9, 1x after.
        check("residuals: early multiplier turn 0 is 100x",
                BattleEngine.earlyCpuMultiplier(0) == 100);
        check("residuals: early multiplier turns 1-9 are 10x",
                BattleEngine.earlyCpuMultiplier(1) == 10
                        && BattleEngine.earlyCpuMultiplier(9) == 10);
        check("residuals: early multiplier turn 10+ is 1x",
                BattleEngine.earlyCpuMultiplier(10) == 1
                        && BattleEngine.earlyCpuMultiplier(500) == 1);
        // NaN/infinity/null/flooding peer inputs complete cleanly.
        String recording = runSpecsToString(
                UUID.fromString("dddddddd-dddd-dddd-dddd-ddddddddddd1"),
                BattleConfig.builder().seed(5).rounds(1)
                        .maxTurnsPerRound(40).build(),
                RobotSpec.fromInstance("Residuals", new ResidualsRobot()),
                RobotSpec.fromInstance("NoOp", new NoOpRobot()));
        check("residuals: battle completes with battle_ended",
                recording.contains("\"type\":\"battle_ended\""));
        check("residuals: no robot_error from sanitised inputs",
                !recording.contains("\"type\":\"robot_error\""));
        check("residuals: debug properties capped and clipped",
                recording.lines()
                        .filter(l -> l.contains("debug_properties"))
                        .allMatch(l -> l.length() < 6000
                                && !l.contains("v".repeat(129))));
        // Constructor CPU is charged: heavy constructor skips,
        // light opponent does not.
        String heavy = runSpecsToString(
                UUID.fromString("dddddddd-dddd-dddd-dddd-ddddddddddd2"),
                BattleConfig.builder().seed(5).rounds(1)
                        .maxTurnsPerRound(40).maxTurnWallMillis(5000)
                        .build(),
                RobotSpec.fromClass(HeavyConstructorRobot.class),
                RobotSpec.fromInstance("Light", new NoOpRobot()));
        check("residuals: constructor CPU charged (skipped turns)",
                heavy.lines()
                        .filter(l -> l.contains("\"skipped_turn\""))
                        .anyMatch(l -> l.contains("HeavyConstructorRobot")));
        check("residuals: light opponent not skipped for constructor",
                heavy.lines()
                        .filter(l -> l.contains("\"skipped_turn\""))
                        .noneMatch(l -> l.contains("\"Light\"")));
        // Utils.getRandom is per-caller-loader, stable per caller.
        check("residuals: Utils.getRandom stable for same caller",
                robocode.util.Utils.getRandom()
                        == robocode.util.Utils.getRandom());
    }

    private static void testAllowlistClassLoader() throws Exception {
        Path jar = robotJar(
                "lucasslf/battle_engine/test/NoOpRobot.properties",
                "robot.classname=lucasslf.battle_engine.test.NoOpRobot\n",
                "data.txt", "hello\n");
        try (AllowlistClassLoader loader = new AllowlistClassLoader(
                jar.toUri().toURL(),
                EngineSelfTest.class.getClassLoader())) {
            String[] blocked = {
                "java.net.Socket",
                "java.nio.channels.SocketChannel",
                "java.nio.file.Files",
                "java.lang.Thread",
                "java.lang.ProcessBuilder",
                "java.lang.ClassLoader",
                "java.lang.reflect.Method",
                "java.util.ServiceLoader",
                "java.util.Formatter",
                "java.util.Timer",
                "java.util.concurrent.Executors",
                "java.util.concurrent.ForkJoinPool",
                "java.beans.XMLDecoder",
                "javax.script.ScriptEngineManager",
                "javax.management.MBeanServerFactory",
                "java.sql.DriverManager",
                "javax.naming.InitialContext",
                "java.rmi.registry.LocateRegistry",
                "jdk.internal.misc.Unsafe",
                "sun.misc.Unsafe",
                "java.io.Console",
                "java.io.FileDescriptor",
                "java.awt.Robot",
                "java.awt.Desktop",
                // Thread escapes (#148): common-pool stream
                // factory and AWT dispatch queue.
                "java.util.stream.StreamSupport",
                "java.awt.EventQueue",
                // Shared-JVM recon (#156).
                "java.lang.StackWalker",
                "lucasslf.battle_engine.BattleEngine",
                "robocode.robotinterfaces.peer.IBasicRobotPeer",
                // On the engine/test classpath but not in the jar:
                // no parent fallback for robot classes.
                "lucasslf.battle_engine.test.SniperRobot",
            };
            for (String name : blocked) {
                check("allowlist: " + name + " unreachable",
                        loadClassThrows(loader, name));
            }
            String[] allowed = {
                "java.lang.Object",
                "java.lang.Math",
                "java.util.ArrayList",
                "java.util.HashMap",
                "java.util.concurrent.ConcurrentHashMap",
                "java.awt.Color",
                "java.awt.Graphics2D",
                "java.awt.geom.Point2D",
                "java.io.ByteArrayOutputStream",
                "java.io.File",
                "java.lang.invoke.LambdaMetafactory",
                "robocode.AdvancedRobot",
                "lucasslf.battle_engine.test.NoOpRobot",
            };
            for (String name : allowed) {
                check("allowlist: " + name + " loads",
                        !loadClassThrows(loader, name));
            }
            check("allowlist: jar resource readable",
                    loader.getResource("data.txt") != null);
            check("allowlist: engine classpath resource unreachable",
                    loader.getResource(
                            "lucasslf/battle_engine/EngineSelfTest.class")
                            == null);
        }
        Files.deleteIfExists(jar);
    }

    private static boolean loadClassThrows(
            ClassLoader loader, String name) {
        try {
            Class.forName(name, false, loader);
            return false;
        } catch (ClassNotFoundException | LinkageError e) {
            return true;
        }
    }

    /** Jar holding NoOpRobot.class plus the given name/content entries. */
    private static Path robotJar(String... nameContentPairs) throws Exception {
        Path jar = Files.createTempFile("loader-robot-", ".jar");
        String classPath = "lucasslf/battle_engine/test/NoOpRobot.class";
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(classPath));
            try (InputStream in = EngineSelfTest.class.getClassLoader()
                    .getResourceAsStream(classPath)) {
                in.transferTo(out);
            }
            out.closeEntry();
            for (int i = 0; i < nameContentPairs.length; i += 2) {
                out.putNextEntry(new JarEntry(nameContentPairs[i]));
                out.write(nameContentPairs[i + 1]
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return jar;
    }

    private static boolean loadThrows(Path jar) {
        try {
            RobotLoader.load(jar);
            return false;
        } catch (java.io.IOException e) {
            return true;
        }
    }

    /**
     * Real-bot-compat: built-in condition names are fully qualified
     * ("robocode.RadarTurnCompleteCondition") and a plain
     * Condition's default name is its class name (CondNameProbe on
     * the original engine). Test0 identifies its radar-complete
     * custom event by that name — with the unqualified name it
     * never fired (0 shots in 50 rounds); with it, it fires.
     */
    private static void testConditionNames() {
        StatusTimeRobot robot = new StatusTimeRobot();
        check("condition-names: radar-complete name is fully qualified",
                "robocode.RadarTurnCompleteCondition".equals(
                        new robocode.RadarTurnCompleteCondition(robot).getName()));
        check("condition-names: gun-complete name is fully qualified",
                "robocode.GunTurnCompleteCondition".equals(
                        new robocode.GunTurnCompleteCondition(robot).getName()));
        robocode.Condition plain = new robocode.Condition() {
            @Override
            public boolean test() {
                return false;
            }
        };
        check("condition-names: plain condition name is its class name",
                plain.getClass().getName().equals(plain.getName()));
    }

    /** Runs a battle between the given specs and returns the recording. */
    private static String runSpecsToString(UUID battleId, BattleConfig config, RobotSpec... specs) throws Exception {
        StringWriter out = new StringWriter();
        try (JsonLinesRecordingWriter writer = new JsonLinesRecordingWriter(out)) {
            BattleEngine engine = new BattleEngine(battleId, config, writer);
            engine.runBattle(List.of(specs));
        }
        return out.toString();
    }

    private static long countLines(Path file, String needle) throws Exception {
        try (var lines = Files.lines(file)) {
            return lines.filter(line -> line.contains(needle)).count();
        }
    }

    /** Turns on which the named scanner recorded a scan event, in order. */
    private static List<Long> scanTurns(String recording, String scanner) {
        List<Long> turns = new ArrayList<>();
        String marker = "\"type\":\"scan\"";
        int i = recording.indexOf(marker);
        while (i >= 0) {
            int lineEnd = recording.indexOf('\n', i);
            String line = lineEnd < 0 ? recording.substring(i) : recording.substring(i, lineEnd);
            if (line.contains("\"scanner\":\"" + scanner + "\"")) {
                int t = line.indexOf("\"turn\":") + 7;
                int e = t;
                while (e < line.length() && Character.isDigit(line.charAt(e))) {
                    e++;
                }
                turns.add(Long.parseLong(line.substring(t, e)));
            }
            i = recording.indexOf(marker, i + 1);
        }
        return turns;
    }

    /** Turns on which the named victim was hit by a bullet, in order. */
    private static List<Long> bulletHitTurns(String recording, String victim) {
        List<Long> turns = new ArrayList<>();
        String marker = "\"type\":\"bullet_hit\"";
        int i = recording.indexOf(marker);
        while (i >= 0) {
            int lineEnd = recording.indexOf('\n', i);
            String line = lineEnd < 0 ? recording.substring(i) : recording.substring(i, lineEnd);
            if (line.contains("\"victim\":\"" + victim + "\"")) {
                int t = line.indexOf("\"turn\":") + 7;
                int e = t;
                while (e < line.length() && Character.isDigit(line.charAt(e))) {
                    e++;
                }
                turns.add(Long.parseLong(line.substring(t, e)));
            }
            i = recording.indexOf(marker, i + 1);
        }
        return turns;
    }

    /** Longest run of consecutive turns in the given (ordered) list. */
    private static long longestConsecutiveRun(List<Long> turns) {
        long best = 0;
        long run = 0;
        long prev = Long.MIN_VALUE;
        for (long t : turns) {
            run = (t == prev + 1) ? run + 1 : 1;
            best = Math.max(best, run);
            prev = t;
        }
        return best;
    }

    /** Largest turn number on a round-1 turn line. */
    private static long lastTurnInRecording(String recording) {
        long last = -1;
        int i = recording.indexOf("\"type\":\"turn\"");
        while (i >= 0) {
            int lineEnd = recording.indexOf('\n', i);
            String line = lineEnd < 0 ? recording.substring(i) : recording.substring(i, lineEnd);
            if (line.contains("\"round\":1")) {
                int t = line.indexOf("\"turn\":") + 7;
                int e = t;
                while (e < line.length() && Character.isDigit(line.charAt(e))) {
                    e++;
                }
                last = Math.max(last, Long.parseLong(line.substring(t, e)));
            }
            i = recording.indexOf("\"type\":\"turn\"", i + 1);
        }
        return last;
    }

    /**
     * True when the scanner's recorded radar heading (degrees) lies
     * inside the target's 36x36 angular span, computed from the
     * recorded positions.
     */
    private static boolean radarHeadingInSpanDegrees(TurnState scanner, TurnState target) {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        boolean first = true;
        double ref = 0;
        for (int i = 0; i < 4; i++) {
            double cx = target.x() + (i % 2 == 0 ? -18.0 : 18.0);
            double cy = target.y() + (i < 2 ? -18.0 : 18.0);
            double rel = normalizeDegrees(Math.toDegrees(Math.atan2(cx - scanner.x(), cy - scanner.y()))
                    - scanner.radarHeading());
            if (first) {
                ref = rel;
                first = false;
            } else {
                while (rel - ref > 180) {
                    rel -= 360;
                }
                while (rel - ref < -180) {
                    rel += 360;
                }
            }
            min = Math.min(min, rel);
            max = Math.max(max, rel);
        }
        return min <= 0 && max >= 0;
    }

    /** Normalizes degrees to (-180, 180]. */
    private static double normalizeDegrees(double d) {
        d %= 360;
        if (d <= -180) {
            d += 360;
        }
        if (d > 180) {
            d -= 360;
        }
        return d;
    }

    private static long countOccurrences(String text, String needle) {
        long n = 0;
        int i = 0;
        while ((i = text.indexOf(needle, i)) >= 0) {
            n++;
            i += needle.length();
        }
        return n;
    }

    /** The x of the named robot on the turn line for the given turn. */
    private static double robotXAtTurn(String recording, String name, long turn) {
        String marker = "\"turn\":" + turn + ",\"robots\":[{\"name\":\"" + name + "\"";
        int i = recording.indexOf(marker);
        if (i < 0) {
            throw new IllegalStateException("no turn line for turn " + turn);
        }
        int xStart = recording.indexOf("\"x\":", i) + 4;
        int xEnd = recording.indexOf(',', xStart);
        return Double.parseDouble(recording.substring(xStart, xEnd));
    }

    /** One robot's recorded state on one turn line (round 1). */
    private record TurnState(double x, double y, double heading, double gunHeading,
                             double radarHeading, double velocity, double energy) {
    }

    /** The named robot's state on the turn line for the given turn (round 1). */
    /** Highest turn number in the recording's turn lines (round 1). */
    private static long maxTurn(String recording) {
        long max = -1;
        int i = recording.indexOf("\"type\":\"turn\"");
        while (i >= 0) {
            int lineEnd = recording.indexOf('\n', i);
            String line = lineEnd < 0 ? recording.substring(i) : recording.substring(i, lineEnd);
            if (line.contains("\"round\":1")) {
                int t = line.indexOf("\"turn\":") + 7;
                int e = t;
                while (e < line.length() && Character.isDigit(line.charAt(e))) {
                    e++;
                }
                max = Math.max(max, Long.parseLong(line.substring(t, e)));
            }
            i = recording.indexOf("\"type\":\"turn\"", i + 1);
        }
        return max;
    }

    private static TurnState turnState(String recording, String name, long turn) {
        String needle = "\"turn\":" + turn + ",";
        int from = 0;
        while (true) {
            int i = recording.indexOf("\"type\":\"turn\"", from);
            if (i < 0) {
                throw new IllegalStateException("no turn line for turn " + turn);
            }
            int lineEnd = recording.indexOf('\n', i);
            String line = lineEnd < 0 ? recording.substring(i) : recording.substring(i, lineEnd);
            if (line.contains("\"round\":1") && line.contains(needle)) {
                int nameAt = line.indexOf("\"name\":\"" + name + "\"");
                if (nameAt < 0) {
                    throw new IllegalStateException("no robot " + name + " on turn " + turn);
                }
                return new TurnState(
                        field(line, nameAt, "x"), field(line, nameAt, "y"),
                        field(line, nameAt, "heading"), field(line, nameAt, "gunHeading"),
                        field(line, nameAt, "radarHeading"), field(line, nameAt, "velocity"),
                        field(line, nameAt, "energy"));
            }
            from = i + 1;
        }
    }

    /** A numeric field of the robot record starting at {@code from}. */
    private static double field(String line, int from, String key) {
        int i = line.indexOf("\"" + key + "\":", from);
        if (i < 0) {
            throw new IllegalStateException("no field " + key);
        }
        int start = i + key.length() + 3;
        int end = start;
        while (end < line.length()) {
            char c = line.charAt(end);
            if (Character.isDigit(c) || c == '.' || c == '-' || c == '+' || c == 'e' || c == 'E') {
                end++;
            } else {
                break;
            }
        }
        return Double.parseDouble(line.substring(start, end));
    }

    /** Body-heading change (degrees, 0..360) between two turn lines. */
    private static double headingDelta(String recording, String name, long fromTurn, long toTurn) {
        return angleDelta(turnState(recording, name, fromTurn).heading(),
                turnState(recording, name, toTurn).heading());
    }

    /** Gun-heading change (degrees, 0..360) between two turn lines. */
    private static double gunHeadingDelta(String recording, String name, long fromTurn, long toTurn) {
        return angleDelta(turnState(recording, name, fromTurn).gunHeading(),
                turnState(recording, name, toTurn).gunHeading());
    }

    /** Radar-heading change (degrees, 0..360) between two turn lines. */
    private static double radarHeadingDelta(String recording, String name, long fromTurn, long toTurn) {
        return angleDelta(turnState(recording, name, fromTurn).radarHeading(),
                turnState(recording, name, toTurn).radarHeading());
    }

    /** Positive (clockwise) change from angle a to angle b, degrees. */
    private static double angleDelta(double a, double b) {
        double d = (b - a) % 360;
        if (d < 0) {
            d += 360;
        }
        return d;
    }

    /** Turn of the first event of the given type for the named robot, or -1. */
    private static long eventTurn(String recording, String type, String robot) {
        String marker = "\"type\":\"" + type + "\"";
        int i = recording.indexOf(marker);
        while (i >= 0) {
            int lineEnd = recording.indexOf('\n', i);
            String line = lineEnd < 0 ? recording.substring(i) : recording.substring(i, lineEnd);
            if (line.contains("\"robot\":\"" + robot + "\"")) {
                int t = line.indexOf("\"turn\":") + 7;
                int e = t;
                while (e < line.length() && Character.isDigit(line.charAt(e))) {
                    e++;
                }
                return Long.parseLong(line.substring(t, e));
            }
            i = recording.indexOf(marker, i + 1);
        }
        return -1;
    }

    /** Turns of every event of the given type whose line contains {@code key}, in order. */
    private static List<Long> eventTurns(String recording, String type, String key) {
        List<Long> turns = new ArrayList<>();
        String marker = "\"type\":\"" + type + "\"";
        int i = recording.indexOf(marker);
        while (i >= 0) {
            int lineEnd = recording.indexOf('\n', i);
            String line = lineEnd < 0 ? recording.substring(i) : recording.substring(i, lineEnd);
            if (line.contains(key)) {
                int t = line.indexOf("\"turn\":") + 7;
                int e = t;
                while (e < line.length() && Character.isDigit(line.charAt(e))) {
                    e++;
                }
                turns.add(Long.parseLong(line.substring(t, e)));
            }
            i = recording.indexOf(marker, i + 1);
        }
        return turns;
    }

    /** One bullet's recorded state on a turn line. */
    private record BulletState(String owner, double x, double y, double heading, double power) {
    }

    /** Bullets on the round-1 turn line for the given turn. */
    private static List<BulletState> bulletsAtTurn(String recording, long turn) {
        String needle = "\"turn\":" + turn + ",";
        int from = 0;
        while (true) {
            int i = recording.indexOf("\"type\":\"turn\"", from);
            if (i < 0) {
                throw new IllegalStateException("no turn line for turn " + turn);
            }
            int lineEnd = recording.indexOf('\n', i);
            String line = lineEnd < 0 ? recording.substring(i) : recording.substring(i, lineEnd);
            if (line.contains("\"round\":1") && line.contains(needle)) {
                List<BulletState> bullets = new ArrayList<>();
                int b = line.indexOf("\"bullets\":[");
                int bEnd = line.indexOf(']', b);
                String arr = line.substring(b, bEnd);
                int o = arr.indexOf("\"owner\":\"");
                while (o >= 0) {
                    int ownerStart = o + 9;
                    int ownerEnd = arr.indexOf('"', ownerStart);
                    String owner = arr.substring(ownerStart, ownerEnd);
                    bullets.add(new BulletState(owner,
                            field(arr, o, "x"), field(arr, o, "y"),
                            field(arr, o, "heading"), field(arr, o, "power")));
                    o = arr.indexOf("\"owner\":\"", ownerEnd);
                }
                return bullets;
            }
            from = i + 1;
        }
    }

    /** Distance between two recorded bullets. */
    private static double distance(BulletState a, BulletState b) {
        return Math.hypot(a.x() - b.x(), a.y() - b.y());
    }

    /** (x, y) of the first shot event for the named robot (the bullet's creation position). */
    private static double[] shotEventPosition(String recording, String robot) {
        String marker = "\"type\":\"shot\"";
        int i = recording.indexOf(marker);
        while (i >= 0) {
            int lineEnd = recording.indexOf('\n', i);
            String line = lineEnd < 0 ? recording.substring(i) : recording.substring(i, lineEnd);
            if (line.contains("\"robot\":\"" + robot + "\"")) {
                return new double[]{field(line, 0, "x"), field(line, 0, "y")};
            }
            i = recording.indexOf(marker, i + 1);
        }
        throw new IllegalStateException("no shot event for " + robot);
    }

    /** Damage of the first bullet_hit event with the given power, or -1 if none. */
    private static double bulletHitDamageForPower(String recording, double power) {
        String marker = "\"type\":\"bullet_hit\"";
        int i = recording.indexOf(marker);
        while (i >= 0) {
            int lineEnd = recording.indexOf('\n', i);
            String line = lineEnd < 0 ? recording.substring(i) : recording.substring(i, lineEnd);
            if (Math.abs(field(line, 0, "power") - power) < 0.001) {
                return field(line, 0, "damage");
            }
            i = recording.indexOf(marker, i + 1);
        }
        return -1;
    }

    /** Highest energy the named robot reached on any round-1 turn line. */
    private static double maxEnergy(String recording, String name) {
        double max = Double.NEGATIVE_INFINITY;
        int i = recording.indexOf("\"type\":\"turn\"");
        while (i >= 0) {
            int lineEnd = recording.indexOf('\n', i);
            String line = lineEnd < 0 ? recording.substring(i) : recording.substring(i, lineEnd);
            if (line.contains("\"round\":1")) {
                int nameAt = line.indexOf("\"name\":\"" + name + "\"");
                if (nameAt >= 0) {
                    max = Math.max(max, field(line, nameAt, "energy"));
                }
            }
            i = recording.indexOf("\"type\":\"turn\"", i + 1);
        }
        return max;
    }

    /** Lifecycle order + fire clamp/heat/bullet-object semantics. */
    private static void testLifecycleEventsAndFireSemantics() throws Exception {
        UUID battleId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbc1");
        BattleConfig config = BattleConfig.builder().seed(11).rounds(2).build();
        LifecycleEventsRobot.events.clear();
        LifecycleEventsRobot.clampedPower = -1;
        runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Lifecycle", new LifecycleEventsRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        List<String> events = LifecycleEventsRobot.events;
        check("lifecycle-events: roundEnded delivered every round",
                events.stream().filter("roundEnded"::equals).count() == 2);
        check("lifecycle-events: battleEnded delivered once",
                events.stream().filter("battleEnded"::equals).count() == 1);
        int battleEndedAt = events.indexOf("battleEnded");
        check("lifecycle-events: battleEnded after final roundEnded",
                battleEndedAt > events.lastIndexOf("roundEnded") - 1
                        && events.get(battleEndedAt - 1).equals("win")
                        || events.get(battleEndedAt - 1).equals("roundEnded"));
        check("fire: power clamped to 3.0", LifecycleEventsRobot.clampedPower == 3.0);
        check("fire: energy drops immediately", LifecycleEventsRobot.energyAfterFire == 97.0);
        check("fire: heat rises immediately", Math.abs(LifecycleEventsRobot.heatAfterFire - 1.6) < 1e-9);
        check("fire: second shot while hot returns null", LifecycleEventsRobot.secondFireNull);
        check("fire: returned bullet object ends inactive",
                LifecycleEventsRobot.trackedBullet != null
                        && !LifecycleEventsRobot.trackedBullet.isActive());
    }

    /**
     * Pass 3 (probe-proven 2026-12-02): waitFor always ticks at
     * least one turn, even when the condition is already true, and
     * a condition true before the tick sets the scan flag for that
     * tick; a frozen radar also scans while the gun turns
     * (moved/turned scan flag). The robot is perfectly still
     * during the already-true wait, so only the scan flag can
     * produce the scan on the wait's tick turn.
     */
    private static void testWaitForTicksAndScanFlag() throws Exception {
        UUID battleId = UUID.fromString("cccccccc-cccc-cccc-cccc-ccccccccccc1");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1)
                .maxTurnsPerRound(120).maxTurnWaitMillis(1000).build();
        WaitScanRobot.scanClocks.clear();
        WaitScanRobot.waitBefore = -1;
        WaitScanRobot.waitAfter = -1;
        runSpecsToString(battleId, config,
                RobotSpec.fromInstance("WaitScan", new WaitScanRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        check("wait-scan: already-true waitFor ticks one turn",
                WaitScanRobot.waitAfter == WaitScanRobot.waitBefore + 1);
        check("wait-scan: scan during the already-true wait tick",
                WaitScanRobot.scanClocks.contains(WaitScanRobot.waitAfter));
        long gunScans = WaitScanRobot.scanClocks.stream()
                .filter(t -> t > WaitScanRobot.gunTurnStart
                        && t <= WaitScanRobot.gunTurnEnd)
                .count();
        check("wait-scan: frozen radar scans while gun turns", gunScans >= 3);
    }

    /**
     * Pass 3: the CPU budget is per robot. A robot busy-waiting
     * 25 ms per turn against the default 6 ms budget (60 ms on the
     * first turn) skips turns after the first, while its light
     * opponent is never skipped for the busy robot's load — the
     * shared wall-clock deadline skipped both.
     */
    private static void testPerRobotCpuBudget() throws Exception {
        UUID battleId = UUID.fromString("cccccccc-cccc-cccc-cccc-ccccccccccc2");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1)
                .maxTurnsPerRound(60).build();
        CpuBudgetRobot.clockAfterFirstExecute = -1;
        CpuBudgetRobot.skippedTurns = 0;
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Busy", new CpuBudgetRobot()),
                RobotSpec.fromInstance("Light", new NoOpRobot()));
        check("cpu-budget: first turn allowance covers 25 ms busy",
                CpuBudgetRobot.clockAfterFirstExecute == 1);
        check("cpu-budget: busy robot skips turns", CpuBudgetRobot.skippedTurns > 0);
        check("cpu-budget: light opponent never skipped",
                recording.lines()
                        .filter(l -> l.contains("\"skipped_turn\""))
                        .noneMatch(l -> l.contains("\"Light\"")));
    }

    /**
     * Issue #87: a spawned thread's CPU is charged to its robot.
     * The main thread parks instantly every turn; only the
     * spinning spawned thread can produce the skipped turns.
     * Small budget keeps the first-10-turns 100x grace short.
     */
    private static void testSpawnedThreadCpuCharged() throws Exception {
        UUID battleId = UUID.fromString("cccccccc-cccc-cccc-cccc-ccccccccccc3");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1)
                .maxTurnsPerRound(40).maxTurnWaitMillis(2).build();
        ThreadSpawnerRobot.stopSpinner = false;
        ThreadSpawnerRobot.skippedTurns = 0;
        String recording;
        try {
            recording = runSpecsToString(battleId, config,
                    RobotSpec.fromInstance("Spawner", new ThreadSpawnerRobot()),
                    RobotSpec.fromInstance("Light", new NoOpRobot()));
        } finally {
            ThreadSpawnerRobot.stopSpinner = true;
        }
        check("spawned-thread cpu: spawner skips turns",
                recording.lines()
                        .filter(l -> l.contains("\"skipped_turn\""))
                        .anyMatch(l -> l.contains("\"Spawner\"")));
        check("spawned-thread cpu: light opponent never skipped",
                recording.lines()
                        .filter(l -> l.contains("\"skipped_turn\""))
                        .noneMatch(l -> l.contains("\"Light\"")));
    }

    /**
     * Issue #87: two robots with identical classnames fight with
     * distinct identities (#1/#2), distinct data directories, and
     * bullets that can hit the same-classname opponent.
     */
    private static void testSameClassnameMirror() throws Exception {
        UUID battleId = UUID.fromString("cccccccc-cccc-cccc-cccc-ccccccccccc4");
        BattleConfig config = BattleConfig.builder().seed(11).rounds(1)
                .maxTurnsPerRound(600).maxTurnWaitMillis(1000).build();
        MirrorRobot.dataDirectories.clear();
        MirrorRobot.bulletHits = 0;
        List<BattleResult> results;
        StringWriter out = new StringWriter();
        try (JsonLinesRecordingWriter writer = new JsonLinesRecordingWriter(out)) {
            BattleEngine engine = new BattleEngine(battleId, config, writer);
            results = engine.runBattle(List.of(
                    RobotSpec.fromInstance(new MirrorRobot()),
                    RobotSpec.fromInstance(new MirrorRobot())));
        }
        String mirror = MirrorRobot.class.getName();
        check("mirror: distinct result identities in order",
                results.size() == 2
                        && results.get(0).robotName().equals(mirror + "#1")
                        && results.get(1).robotName().equals(mirror + "#2"));
        check("mirror: recording participants are the identities",
                out.toString().contains("\"participants\":[\""
                        + mirror + "#1\",\"" + mirror + "#2\"]"));
        check("mirror: bullets hit same-classname opponent",
                MirrorRobot.bulletHits > 0
                        && results.stream().anyMatch(r -> r.bulletDamage() > 0));
        check("mirror: distinct data directories",
                MirrorRobot.dataDirectories.size() == 2
                        && !MirrorRobot.dataDirectories.get(0)
                                .equals(MirrorRobot.dataDirectories.get(1)));
    }

    /**
     * Pass 5 (SkipRemainingProbe): on skipped turns remaining
     * values freeze while position/headings advance, so the
     * robot overshoots its commanded turn/move totals.
     */
    private static void testSkippedTurnRemainingFreeze() throws Exception {
        UUID battleId = UUID.fromString("dddddddd-dddd-dddd-dddd-ddddddddddd1");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1)
                .maxTurnsPerRound(120).build();
        runSpecsToString(battleId, config,
                RobotSpec.fromInstance("SkipFreeze", new SkipFreezeRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        double displacement = Math.hypot(SkipFreezeRobot.endX - SkipFreezeRobot.startX,
                SkipFreezeRobot.endY - SkipFreezeRobot.startY);
        double remainingDrop = 1000 - SkipFreezeRobot.distRemainingAfter;
        check("skip-freeze: turns were skipped", SkipFreezeRobot.skipped > 0);
        check("skip-freeze: displacement exceeds remaining drop (freeze) disp=" + displacement + " drop=" + remainingDrop + " skipped=" + SkipFreezeRobot.skipped,
                displacement > remainingDrop + 10);
        check("skip-freeze: gun overshoots commanded 180 deg",
                SkipFreezeRobot.gunTurned > 190);
    }

    /** Pass 5 (QuotaS0-S11 probes): 200000-byte total quota. */
    private static void testDataQuotaEnforcement() throws Exception {
        UUID battleId = UUID.fromString("dddddddd-dddd-dddd-dddd-ddddddddddd2");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1)
                .maxTurnsPerRound(30).maxTurnWaitMillis(1000).build();
        QuotaRobot.fileLength = -1;
        QuotaRobot.exception = "";
        runSpecsToString(battleId, config,
                RobotSpec.fromInstance("Quota", new QuotaRobot()),
                RobotSpec.fromInstance("Target", new NoOpRobot()));
        check("quota: getDataFile creates the file", QuotaRobot.dataFileCreated);
        check("quota: subpath denied", QuotaRobot.subpathDenied);
        check("quota: write rejected at 200000 in 1000-byte chunks (got " + QuotaRobot.fileLength + ")",
                QuotaRobot.fileLength == 200000);
        check("quota: IOException message", QuotaRobot.exception != null
                && QuotaRobot.exception.contains("filesystem quota of: 200000"));
        check("quota: available after == 0 (got " + QuotaRobot.quotaAfter + ")", QuotaRobot.quotaAfter == 0);
    }

    /** Pass 5 (OverkillProbe): bullet credit caps at victim energy. */
    private static void testBulletOverkillCap() throws Exception {
        UUID battleId = UUID.fromString("dddddddd-dddd-dddd-dddd-ddddddddddd3");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1)
                .maxTurnWaitMillis(1000).build();
        StringWriter out = new StringWriter();
        List<BattleResult> results;
        try (JsonLinesRecordingWriter writer = new JsonLinesRecordingWriter(out)) {
            BattleEngine engine = new BattleEngine(battleId, config, writer);
            results = engine.runBattle(List.of(
                    RobotSpec.fromInstance("Overkill", new OverkillRobot()),
                    RobotSpec.fromInstance("Target", new NoOpRobot())));
        }
        BattleResult shooter = results.get(0);
        check("overkill: bulletDamage caps at 100 (not 112)",
                shooter.bulletDamage() == 100);
        check("overkill: score 180 (50+10+100+20 kill bonus)",
                shooter.score() == 180);
        check("overkill: shooter firsts == 1", shooter.firsts() == 1);
        check("overkill: target seconds == 1", results.get(1).seconds() == 1);
    }

    /**
     * Issue #149: robot stdout/stderr sabotage (fake BattleResult,
     * forged fault marker, stream close, flood) routes to the
     * robot's console capture and never reaches the real streams,
     * so it cannot force a double forfeit; load and per-round
     * re-instantiation failures attribute to the culprit's index.
     */
    private static void testOutputSabotageRoutedAndFaultAttribution()
            throws Exception {
        UUID battleId = UUID.fromString("dddddddd-dddd-dddd-dddd-ddddddddddd4");
        BattleConfig config = BattleConfig.builder().seed(5).rounds(1)
                .maxTurnsPerRound(30).maxTurnWaitMillis(1000).build();
        PrintStream realOut = System.out;
        PrintStream realErr = System.err;
        ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
        ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
        PrintStream captureOut = new PrintStream(
                capturedOut, true, StandardCharsets.UTF_8);
        PrintStream captureErr = new PrintStream(
                capturedErr, true, StandardCharsets.UTF_8);
        String recording;
        boolean streamsRestored;
        System.setOut(captureOut);
        System.setErr(captureErr);
        try {
            recording = runSpecsToString(battleId, config,
                    RobotSpec.fromInstance("Saboteur",
                            new SabotageOutputRobot()),
                    RobotSpec.fromInstance("Target", new NoOpRobot()));
            streamsRestored = System.out == captureOut
                    && System.err == captureErr;
        } finally {
            System.setOut(realOut);
            System.setErr(realErr);
        }
        check("sabotage: battle completes and streams restored",
                streamsRestored
                        && recording.contains("\"type\":\"battle_ended\""));
        check("sabotage: fake BattleResult/flood never reach real stdout",
                !capturedOut.toString(StandardCharsets.UTF_8)
                        .contains("BattleResult")
                        && !capturedOut.toString(StandardCharsets.UTF_8)
                                .contains("flood"));
        check("sabotage: forged markers never reach real stderr",
                !capturedErr.toString(StandardCharsets.UTF_8)
                        .contains("ROBOT_FAULT")
                        && !capturedErr.toString(StandardCharsets.UTF_8)
                                .contains("cannot instantiate"));
        check("sabotage: robot output lands in console capture",
                recording.contains("\"type\":\"console\"")
                        && recording.contains("flood"));

        // Load failure attributes by index (robot 2 here).
        ConstructorFailRobot.constructions = 2;
        RobotFaultException loadFault = null;
        try {
            runSpecsToString(battleId, config,
                    RobotSpec.fromInstance("Target", new NoOpRobot()),
                    RobotSpec.fromClass(ConstructorFailRobot.class));
        } catch (RobotFaultException e) {
            loadFault = e;
        }
        check("attribution: load failure faults robot index 1",
                loadFault != null && loadFault.robotIndex() == 1
                        && loadFault.reason().equals("instantiate"));

        // Per-round re-instantiation failure (round 2 reset)
        // attributes by index instead of double-forfeiting.
        ConstructorFailRobot.constructions = 0;
        RobotFaultException resetFault = null;
        try {
            runSpecsToString(battleId,
                    BattleConfig.builder().seed(5).rounds(2)
                            .maxTurnsPerRound(10)
                            .maxTurnWaitMillis(1000).build(),
                    RobotSpec.fromClass(ConstructorFailRobot.class),
                    RobotSpec.fromInstance("Target", new NoOpRobot()));
        } catch (RobotFaultException e) {
            resetFault = e;
        }
        check("attribution: re-instantiation failure faults index 0",
                resetFault != null && resetFault.robotIndex() == 0
                        && resetFault.reason().equals("reinstantiate"));
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS" : "FAIL") + " - " + name);
        if (!ok) {
            failures++;
        }
    }
}
