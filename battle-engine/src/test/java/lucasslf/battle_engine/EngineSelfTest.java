package lucasslf.battle_engine;

import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lucasslf.battle_engine.recording.JsonLinesRecordingWriter;
import lucasslf.battle_engine.test.AccelRobot;
import lucasslf.battle_engine.test.DroidSweeperRobot;
import lucasslf.battle_engine.test.GunRadarRobot;
import lucasslf.battle_engine.test.MoverRobot;
import lucasslf.battle_engine.test.NoOpRobot;
import lucasslf.battle_engine.test.RescanRobot;
import lucasslf.battle_engine.test.ScanLoggerRobot;
import lucasslf.battle_engine.test.ShooterRobot;
import lucasslf.battle_engine.test.TurnMoveRobot;
import lucasslf.battle_engine.test.WallRobot;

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
        testNoOpFullBattle();
        testDeterminism();
        testNonDefaultConfig();
        testShooting();
        testMoverMoves();
        testMovementPhysicsUnits();
        testDecelerationProfile();
        testTurnRateVsVelocity();
        testWallStop();
        testGunRadarTurnRates();
        testScanRuleGeometry();
        testSlowSweepScans();
        testStationaryRadarNoScan();
        testRescanFrozenRadar();
        testDroidNeverScans();
        if (failures == 0) {
            System.out.println("EngineSelfTest: ALL CHECKS PASSED");
        } else {
            System.out.println("EngineSelfTest: " + failures + " CHECK(S) FAILED");
            System.exit(1);
        }
    }

    // --- checks -------------------------------------------------------

    /**
     * Slice 1 exit check: a no-op robot survives a full 50-round
     * battle and produces a BattleResult plus a recording.
     */
    private static void testNoOpFullBattle() throws Exception {
        UUID battleId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        BattleConfig config = BattleConfig.builder().seed(42).build();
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
                // Both alive at every round end: +50 survival x 50 rounds.
                // No winner (both alive), so no firsts / survivor bonus.
                check("no-op: " + r.robotName() + " score == 2500", r.score() == 2500);
                check("no-op: " + r.robotName() + " survival == 2500", r.survival() == 2500);
                check("no-op: " + r.robotName() + " firsts == 0", r.firsts() == 0);
                check("no-op: " + r.robotName() + " seconds == 0", r.seconds() == 0);
            }
            long rounds = countLines(recordingFile, "\"type\":\"round_started\"");
            long turns = countLines(recordingFile, "\"type\":\"turn\"");
            check("no-op: 50 round_started events", rounds == 50);
            check("no-op: 50000 turn events (50 rounds x 1000-turn cap)", turns == 50_000);
            check("no-op: battle_ended event present",
                    countLines(recordingFile, "\"type\":\"battle_ended\"") == 1);
        } finally {
            Files.deleteIfExists(recordingFile);
        }
    }

    /** Same config + seed + robots = byte-identical recording. */
    private static void testDeterminism() throws Exception {
        UUID battleId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        BattleConfig config = BattleConfig.builder().seed(7).rounds(3).maxTurnsPerRound(200).build();
        String first = runToString(battleId, config, "MoverA", "MoverB");
        String second = runToString(battleId, config, "MoverA", "MoverB");
        check("determinism: identical recordings for same config+seed", first.equals(second));
        check("determinism: recording is non-trivial", first.length() > 10_000);
    }

    /** A non-default config runs, and a different seed changes the battle. */
    private static void testNonDefaultConfig() throws Exception {
        UUID battleId = UUID.fromString("33333333-3333-3333-3333-333333333333");
        BattleConfig config = BattleConfig.builder()
                .seed(99).rounds(10).battlefieldWidth(1000).battlefieldHeight(800).build();
        String recording = runToString(battleId, config, "MoverA", "NoOpB");
        check("config: 10 round_started events", countOccurrences(recording, "\"type\":\"round_started\"") == 10);
        check("config: battle_started records 1000x800",
                recording.contains("\"battlefieldWidth\":1000")
                        && recording.contains("\"battlefieldHeight\":800"));
        String otherSeed = runToString(battleId,
                BattleConfig.builder().seed(100).rounds(10).battlefieldWidth(1000).battlefieldHeight(800).build(),
                "MoverA", "NoOpB");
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
            results = engine.runBattle(List.of(
                    RobotSpec.fromInstance("Shooter", new ShooterRobot()),
                    RobotSpec.fromInstance("Target", new NoOpRobot())));
        }
        recording = out.toString();
        // Gun heat (1.2 for power 1, cooling 0.1/turn) means not every
        // fire() produces a shot; the first shot of each round always
        // does (gun heat resets to 0 at round start).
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
    }

    /**
     * Slice 2: {@code ahead(100)} from rest follows the old engine's
     * smooth deceleration profile — velocities 1,2,3,4,5,6,7,8, then
     * 8s, then 7,5,3, and 0 on the final turn — and covers exactly
     * 100 px (probe trace: reference-battles/probe/README.md).
     */
    private static void testDecelerationProfile() throws Exception {
        UUID battleId = UUID.fromString("66666666-6666-6666-6666-666666666666");
        BattleConfig config = BattleConfig.builder().seed(11).rounds(1).maxTurnsPerRound(120).build();
        String recording = runSpecsToString(battleId, config,
                RobotSpec.fromInstance("AccelA", new AccelRobot()),
                RobotSpec.fromInstance("NoOpB", new NoOpRobot()));
        double[] expected = {1, 2, 3, 4, 5, 6, 7, 8, 8, 8, 8, 8, 8, 8, 7, 5, 3, 0};
        boolean profileOk = true;
        for (int t = 0; t < expected.length; t++) {
            double v = turnState(recording, "AccelA", t).velocity();
            if (Math.abs(v - expected[t]) > 1e-9) {
                profileOk = false;
                System.out.println("  profile mismatch at turn " + t + ": got " + v + ", want " + expected[t]);
            }
        }
        check("deceleration: velocity profile 1..8, cruise, 7,5,3,0", profileOk);
        TurnState start = turnState(recording, "AccelA", 0);
        TurnState end = turnState(recording, "AccelA", 17);
        double moved = Math.hypot(end.x() - start.x(), end.y() - start.y());
        // Tolerance 1e-3: the recording rounds positions to 4 decimals.
        check("deceleration: 99 px covered between turn 0 and turn 17 (100 total)",
                Math.abs(moved - 99) < 1e-3);
        check("deceleration: no wall hit during the move",
                countOccurrences(recording, "\"type\":\"wall_hit\"") == 0);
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
        BattleConfig config = BattleConfig.builder().seed(11).rounds(1).maxTurnsPerRound(40).build();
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
     * robotSize/2 (18 px) from the wall regardless of heading, takes
     * wall damage max(0.5*|velocity| - 1, 0), and stays put.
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
        double expectedDamage = Math.max(0.5 * Math.abs(beforeHit.velocity()) - 1, 0);
        check("wall: velocity is 0 on the hit turn", atHit.velocity() == 0);
        check("wall: energy drops by the wall damage for the impact velocity",
                Math.abs((beforeHit.energy() - atHit.energy()) - expectedDamage) < 1e-9);
        double margin = Math.min(Math.min(atHit.x(), 800 - atHit.x()),
                Math.min(atHit.y(), 600 - atHit.y()));
        check("wall: stopped exactly robotSize/2 (18 px) from the wall",
                Math.abs(margin - 18) < 1e-6);
        TurnState later = turnState(recording, "WallA", hitTurn + 5);
        check("wall: robot stays put after the hit",
                Math.abs(later.x() - atHit.x()) < 1e-9 && Math.abs(later.y() - atHit.y()) < 1e-9);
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
        boolean radarOk = true;
        for (int k = 18; k <= 25; k++) {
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
                .battlefieldWidth(300).battlefieldHeight(300).build();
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
                .battlefieldWidth(300).battlefieldHeight(300).build();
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
     * Slice 3: rescan() with a frozen radar fires on (nearly) every
     * turn the target is in the beam, and every such scan really has
     * the radar heading inside the target's angular span.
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
        check("rescan: scans on at least 95% of the turns after the freeze",
                afterFreeze >= 0.95 * (lastTurn - firstScan));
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

    // --- helpers ------------------------------------------------------

    private static String runToString(UUID battleId, BattleConfig config, String nameA, String nameB) throws Exception {
        return runSpecsToString(battleId, config,
                RobotSpec.fromInstance(nameA, new MoverRobot()),
                RobotSpec.fromInstance(nameB, new NoOpRobot()));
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

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS" : "FAIL") + " - " + name);
        if (!ok) {
            failures++;
        }
    }
}
