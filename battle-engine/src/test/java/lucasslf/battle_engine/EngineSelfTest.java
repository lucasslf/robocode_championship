package lucasslf.battle_engine;

import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import lucasslf.battle_engine.recording.JsonLinesRecordingWriter;
import lucasslf.battle_engine.test.MoverRobot;
import lucasslf.battle_engine.test.NoOpRobot;
import lucasslf.battle_engine.test.ShooterRobot;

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

    // --- helpers ------------------------------------------------------

    private static String runToString(UUID battleId, BattleConfig config, String nameA, String nameB) throws Exception {
        StringWriter out = new StringWriter();
        try (JsonLinesRecordingWriter writer = new JsonLinesRecordingWriter(out)) {
            BattleEngine engine = new BattleEngine(battleId, config, writer);
            engine.runBattle(List.of(
                    RobotSpec.fromInstance(nameA, new MoverRobot()),
                    RobotSpec.fromInstance(nameB, new NoOpRobot())));
        }
        return out.toString();
    }

    private static long countLines(Path file, String needle) throws Exception {
        try (var lines = Files.lines(file)) {
            return lines.filter(line -> line.contains(needle)).count();
        }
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

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS" : "FAIL") + " - " + name);
        if (!ok) {
            failures++;
        }
    }
}
