package lucasslf.battle_service.core;

import lucasslf.battle_engine.BattleConfig;
import lucasslf.battle_engine.BattleEngine;
import lucasslf.battle_engine.RobotSpec;
import lucasslf.battle_engine.recording.JsonLinesRecordingWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import robocode.AdvancedRobot;
import robocode.Robot;
import robocode.ScannedRobotEvent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Battle-runner slice 2 + anti-cheat binding/continuity: the
 * supervisor validates the sandbox recording against the expected
 * participants and recomputes scores from events. Synthetic
 * recordings cover the tamper cases; real engine recordings
 * (generated in-test, no fixture files) must pass.
 */
class RecordingValidatorTest {

    private static final UUID BATTLE_ID =
            UUID.fromString("00000000-0000-0000-0000-0000000000aa");
    private static final List<String> EXPECTED =
            List.of("test.A", "test.B");
    private static final BattleConfig CONFIG = BattleConfig.builder()
            .seed(42).rounds(1).battlefieldWidth(800).battlefieldHeight(600)
            .initialEnergy(10)
            .build();

    private static List<BattleResult> validate(Path file,
                                               BattleConfig config,
                                               List<BattleResult> stdout)
            throws IOException {
        return RecordingValidator.validate(
                file, BATTLE_ID, config, EXPECTED, stdout);
    }

    private static String configJson(int rounds, int maxTurnsPerRound,
                                     int maxConsecutiveDraws,
                                     double initialEnergy) {
        return "{\"battlefieldWidth\":800,\"battlefieldHeight\":600,"
                + "\"rounds\":" + rounds
                + ",\"maxTurnsPerRound\":" + maxTurnsPerRound
                + ",\"gunCoolingRate\":0.1,\"inactivityTime\":450"
                + ",\"maxConsecutiveDraws\":" + maxConsecutiveDraws
                + ",\"initialEnergy\":" + initialEnergy
                + ",\"robotSize\":36,\"initialGunHeat\":3}";
    }

    private static String battleStarted(String configJson) {
        return "{\"type\":\"battle_started\",\"battleId\":\"" + BATTLE_ID
                + "\",\"config\":" + configJson
                + ",\"participants\":[\"test.A\",\"test.B\"]}";
    }

    private static String turnLine(int round, int turn, double heatA,
                                   double heatB, double energyA,
                                   double energyB, double scoreA,
                                   double scoreB, boolean aliveB) {
        return String.format(Locale.ROOT,
                "{\"type\":\"turn\",\"battleId\":\"%s\",\"round\":%d,"
                        + "\"turn\":%d,\"robots\":["
                        + "{\"name\":\"test.A\",\"alive\":true,\"x\":100,"
                        + "\"y\":100,\"heading\":0,\"gunHeading\":0,"
                        + "\"radarHeading\":0,\"velocity\":0,"
                        + "\"energy\":%.4f,\"gunHeat\":%.4f,\"score\":%.4f},"
                        + "{\"name\":\"test.B\",\"alive\":%s,\"x\":100,"
                        + "\"y\":140,\"heading\":0,\"gunHeading\":0,"
                        + "\"radarHeading\":0,\"velocity\":0,"
                        + "\"energy\":%.4f,\"gunHeat\":%.4f,\"score\":%.4f}],"
                        + "\"bullets\":[]}",
                BATTLE_ID, round, turn, energyA, heatA, scoreA,
                aliveB, energyB, heatB, scoreB);
    }

    /**
     * One legal round: both idle while the guns cool (heat 3.0
     * cooling 0.1/turn reaches 0 at the turn-29 snapshot), A fires
     * power 2 on turn 30 (energy 10 -&gt; 8); the bullet (speed
     * 14) flies north from (100,100) and reaches B's box at
     * (100,140) on turn 31 (hit bonus +6 -&gt; 14), B takes the
     * full 10 damage and dies by bullet. A: survival
     * 50 + bonus 10 + bullet 10 + bullet kill bonus 2 = 72,
     * firsts 1. B: 0, seconds 1.
     */
    private static List<String> validRecording() {
        String id = BATTLE_ID.toString();
        List<String> lines = new ArrayList<>();
        lines.add(battleStarted(configJson(1, Integer.MAX_VALUE, 10, 10)));
        lines.add("{\"type\":\"round_started\",\"battleId\":\"" + id
                + "\",\"round\":1}");
        for (int turn = 0; turn < 30; turn++) {
            double heat = 3 - 0.1 * (turn + 1);
            lines.add(turnLine(1, turn, heat, heat, 10, 10, 0, 0, true));
        }
        lines.add("{\"type\":\"shot\",\"battleId\":\"" + id
                + "\",\"round\":1,\"turn\":30,\"robot\":\"test.A\","
                + "\"power\":2,\"x\":100,\"y\":100,\"heading\":0}");
        // Turn-30 snapshot: bullet in flight at (100,114).
        lines.add(turnLine(1, 30, 1.3, 0, 8, 10, 0, 0, true)
                .replace("\"bullets\":[]",
                        "\"bullets\":[{\"owner\":\"test.A\",\"x\":100,"
                                + "\"y\":114,\"prevX\":100,\"prevY\":100,"
                                + "\"heading\":0,\"power\":2,"
                                + "\"color\":\"#00ff00\"}]"));
        lines.add("{\"type\":\"death\",\"battleId\":\"" + id
                + "\",\"round\":1,\"turn\":31,\"robot\":\"test.B\","
                + "\"killer\":\"test.A\",\"cause\":\"bullet\"}");
        lines.add("{\"type\":\"bullet_hit\",\"battleId\":\"" + id
                + "\",\"round\":1,\"turn\":31,\"shooter\":\"test.A\","
                + "\"victim\":\"test.B\",\"power\":2,\"damage\":10,"
                + "\"victimEnergy\":0}");
        lines.add(turnLine(1, 31, 1.2, 0, 14, 0, 12, 0, false));
        lines.add("{\"type\":\"round_ended\",\"battleId\":\"" + id
                + "\",\"round\":1,\"turns\":32,\"winner\":\"test.A\"}");
        lines.add("{\"type\":\"battle_ended\",\"battleId\":\"" + id
                + "\",\"endReason\":\"completed\",\"results\":["
                + resultJson("test.A", 72, 50, 10, 10, 0, 0, 1, 0)
                + ","
                + resultJson("test.B", 0, 0, 0, 0, 0, 0, 0, 1)
                + "]}");
        return lines;
    }

    /**
     * Two drawn rounds (turn cap 1, both alive) then match_killed:
     * legal only when maxConsecutiveDraws is 2.
     */
    private static List<String> inconclusiveRecording(int maxDraws) {
        String id = BATTLE_ID.toString();
        List<String> lines = new ArrayList<>();
        lines.add(battleStarted(configJson(5, 1, maxDraws, 100)));
        for (int round = 1; round <= 2; round++) {
            lines.add("{\"type\":\"round_started\",\"battleId\":\"" + id
                    + "\",\"round\":" + round + "}");
            lines.add(turnLine(round, 0, 2.9, 2.9, 100, 100,
                    (round - 1) * 50, (round - 1) * 50, true));
            lines.add("{\"type\":\"round_ended\",\"battleId\":\"" + id
                    + "\",\"round\":" + round
                    + ",\"turns\":1,\"winner\":null}");
        }
        lines.add("{\"type\":\"match_killed\",\"battleId\":\"" + id
                + "\",\"round\":2,\"turn\":0,\"reason\":\"inconclusive\"}");
        lines.add("{\"type\":\"battle_ended\",\"battleId\":\"" + id
                + "\",\"endReason\":\"inconclusive\",\"results\":["
                + resultJson("test.A", 100, 100, 0, 0, 0, 0, 2, 0)
                + ","
                + resultJson("test.B", 100, 100, 0, 0, 0, 0, 2, 0)
                + "]}");
        return lines;
    }

    private static String resultJson(String name, int score, int survival,
                                     int survivalBonus, int bulletDamage,
                                     int ramDamageTimes2, int ramBonus,
                                     int firsts, int seconds) {
        return "{\"battleId\":\"" + BATTLE_ID + "\",\"robotName\":\"" + name
                + "\",\"score\":" + score + ",\"survival\":" + survival
                + ",\"survivalBonus\":" + survivalBonus
                + ",\"bulletDamage\":" + bulletDamage
                + ",\"ramDamageTimes2\":" + ramDamageTimes2
                + ",\"ramBonus\":" + ramBonus + ",\"firsts\":" + firsts
                + ",\"seconds\":" + seconds + "}";
    }

    private static List<BattleResult> stdoutResults() {
        return List.of(
                new BattleResult(BATTLE_ID.toString(), "test.A",
                        72, 50, 10, 10, 0, 0, 1, 0),
                new BattleResult(BATTLE_ID.toString(), "test.B",
                        0, 0, 0, 0, 0, 0, 0, 1));
    }

    private static Path writeRecording(Path dir, List<String> lines)
            throws IOException {
        Path file = dir.resolve("recording.jsonl");
        Files.write(file, lines, StandardCharsets.UTF_8);
        return file;
    }

    private static void assertRejected(Path dir, List<String> lines,
                                       String messagePart)
            throws IOException {
        IOException e = assertThrows(IOException.class, () ->
                validate(writeRecording(dir, lines),
                        CONFIG, stdoutResults()));
        assertTrue(e.getMessage().contains(messagePart),
                e.getMessage() + " (expected to contain " + messagePart
                        + ")");
    }

    @Test
    void schemaV2CaptureEventsPass(@TempDir Path dir) throws Exception {
        List<String> lines = new ArrayList<>(validRecording());
        lines.set(0, lines.get(0).replace("\"battle_started\"",
                "\"battle_started\",\"schemaVersion\":2"));
        String id = BATTLE_ID.toString();
        lines.add(2, "{\"type\":\"console\",\"battleId\":\"" + id
                + "\",\"round\":1,\"turn\":0,\"robot\":\"test.A\""
                + ",\"text\":\"hello\"}");
        lines.add(3, "{\"type\":\"paint\",\"battleId\":\"" + id
                + "\",\"round\":1,\"turn\":0,\"robot\":\"test.A\""
                + ",\"ops\":[{\"op\":\"text\",\"x\":0,\"y\":0,"
                + "\"text\":\"hi\",\"fontSize\":12,"
                + "\"dash\":[4,2],\"clip\":[0,0,800,600],"
                + "\"color\":\"#ff0000\"}],\"truncated\":true}");
        lines.add(lines.size() - 2,
                "{\"type\":\"debug_properties\",\"battleId\":\"" + id
                + "\",\"round\":1,\"turn\":31,\"robot\":\"test.A\""
                + ",\"properties\":{\"k\":\"v\"},"
                + "\"truncated\":true}");
        assertEquals(2, validate(writeRecording(dir, lines),
                CONFIG, stdoutResults()).size());
    }

    @Test
    void trailingCaptureAfterBattleEndedTolerated(@TempDir Path dir)
            throws Exception {
        // Capture events race battle_ended from robot threads;
        // a console line landing after it must not void the
        // battle as invalid_recording (Augur vs KurtBot feedback).
        List<String> lines = schemaV2Recording();
        lines.add(consoleLine("test.A", "late print"));
        assertEquals(2, validate(writeRecording(dir, lines),
                CONFIG, stdoutResults()).size());
        // Non-capture events after battle_ended still reject.
        lines.add(lines.get(1));
        assertRejected(dir, lines, "event after battle_ended");
    }

    @Test
    void bulletMissedConsumesWallCrosserNotNearWallSurvivor(
            @TempDir Path dir) throws Exception {
        // AugurLab vs Shadow (2026-12-09): on the bullet_missed
        // turn a surviving bullet ends at y=596.97, inside the
        // validator's +0.05 wall tolerance but short of the
        // engine's exact 597 margin, while a second bullet
        // crosses the margin and is the one that missed.
        // First-match consumption ate the survivor's tracked
        // shot; its snapshot bullet then matched nothing and a
        // legal battle voided as invalid_recording.
        String id = BATTLE_ID.toString();
        BattleConfig config = BattleConfig.builder()
                .seed(42).rounds(1).battlefieldWidth(800)
                .battlefieldHeight(600).initialEnergy(10)
                .maxTurnsPerRound(76).build();
        List<String> lines = new ArrayList<>();
        lines.add(battleStarted(configJson(1, 76, 10, 10)));
        lines.add("{\"type\":\"round_started\",\"battleId\":\"" + id
                + "\",\"round\":1}");
        for (int turn = 0; turn < 76; turn++) {
            if (turn == 30 || turn == 46) {
                double power = turn == 30 ? 3 : 0.9667;
                lines.add(String.format(Locale.ROOT,
                        "{\"type\":\"shot\",\"battleId\":\"%s\","
                                + "\"round\":1,\"turn\":%d,"
                                + "\"robot\":\"test.A\",\"power\":%.4f,"
                                + "\"x\":400,\"y\":101.97,\"heading\":0}",
                        id, turn, power));
            }
            if (turn == 74 || turn == 75) {
                lines.add("{\"type\":\"bullet_missed\",\"battleId\":\""
                        + id + "\",\"round\":1,\"turn\":" + turn
                        + ",\"shooter\":\"test.A\"}");
            }
            double heatA;
            if (turn < 30) {
                heatA = Math.max(0, 3 - 0.1 * (turn + 1));
            } else if (turn < 46) {
                heatA = Math.max(0, 1.5 - 0.1 * (turn - 30));
            } else {
                heatA = Math.max(0,
                        1 + 0.9667 / 5 - 0.1 - 0.1 * (turn - 46));
            }
            double heatB = Math.max(0, 3 - 0.1 * (turn + 1));
            double energyA = turn < 30 ? 10
                    : turn < 46 ? 7 : 10 - 3 - 0.9667;
            StringBuilder bullets = new StringBuilder();
            if (turn >= 30 && turn <= 74) {
                // Survivor: power 3, speed 11, y=596.97 at turn 74.
                double y = 101.97 + 11.0 * (turn - 29);
                bullets.append(String.format(Locale.ROOT,
                        "{\"owner\":\"test.A\",\"x\":400,\"y\":%.4f,"
                                + "\"prevX\":400,\"prevY\":%.4f,"
                                + "\"heading\":0,\"power\":3}",
                        y, y - 11));
            }
            if (turn >= 46 && turn <= 73) {
                // Crosser: power 0.9667, speed 17.0999, crosses
                // y=597 on turn 74 and is gone from the snapshot.
                double y = 101.97 + (20 - 3 * 0.9667) * (turn - 45);
                if (bullets.length() > 0) {
                    bullets.append(',');
                }
                bullets.append(String.format(Locale.ROOT,
                        "{\"owner\":\"test.A\",\"x\":400,\"y\":%.4f,"
                                + "\"prevX\":400,\"prevY\":%.4f,"
                                + "\"heading\":0,\"power\":0.9667}",
                        y, y - (20 - 3 * 0.9667)));
            }
            lines.add(String.format(Locale.ROOT,
                    "{\"type\":\"turn\",\"battleId\":\"%s\",\"round\":1,"
                            + "\"turn\":%d,\"robots\":["
                            + "{\"name\":\"test.A\",\"alive\":true,"
                            + "\"x\":400,\"y\":101.97,\"heading\":0,"
                            + "\"gunHeading\":0,\"radarHeading\":0,"
                            + "\"velocity\":0,\"energy\":%.4f,"
                            + "\"gunHeat\":%.4f,\"score\":0},"
                            + "{\"name\":\"test.B\",\"alive\":true,"
                            + "\"x\":100,\"y\":100,\"heading\":0,"
                            + "\"gunHeading\":0,\"radarHeading\":0,"
                            + "\"velocity\":0,\"energy\":10,"
                            + "\"gunHeat\":%.4f,\"score\":0}],"
                            + "\"bullets\":[%s]}",
                    id, turn, energyA, heatA, heatB, bullets));
        }
        lines.add("{\"type\":\"round_ended\",\"battleId\":\"" + id
                + "\",\"round\":1,\"turns\":76,\"winner\":null}");
        lines.add("{\"type\":\"battle_ended\",\"battleId\":\"" + id
                + "\",\"endReason\":\"completed\",\"results\":["
                + resultJson("test.A", 50, 50, 0, 0, 0, 0, 1, 0)
                + ","
                + resultJson("test.B", 50, 50, 0, 0, 0, 0, 1, 0)
                + "]}");
        List<BattleResult> stdout = List.of(
                new BattleResult(id, "test.A", 50, 50, 0, 0, 0, 0, 1, 0),
                new BattleResult(id, "test.B", 50, 50, 0, 0, 0, 0, 1, 0));
        assertEquals(2, validate(writeRecording(dir, lines),
                config, stdout).size());
    }

    @Test
    void schemaV1RejectsCaptureEvents(@TempDir Path dir) throws Exception {
        List<String> lines = new ArrayList<>(validRecording());
        lines.add(2, "{\"type\":\"console\",\"battleId\":\""
                + BATTLE_ID + "\",\"round\":1,\"turn\":0,"
                + "\"robot\":\"test.A\",\"text\":\"hello\"}");
        assertRejected(dir, lines, "schema v1");
    }

    @Test
    void unsupportedSchemaVersionRejected(@TempDir Path dir)
            throws Exception {
        List<String> lines = new ArrayList<>(validRecording());
        lines.set(0, lines.get(0).replace("\"battle_started\"",
                "\"battle_started\",\"schemaVersion\":3"));
        assertRejected(dir, lines, "unsupported recording schemaVersion");
    }

    @Test
    void oversizedConsoleRejected(@TempDir Path dir) throws Exception {
        List<String> lines = new ArrayList<>(validRecording());
        lines.set(0, lines.get(0).replace("\"battle_started\"",
                "\"battle_started\",\"schemaVersion\":2"));
        lines.add(2, "{\"type\":\"console\",\"battleId\":\""
                + BATTLE_ID + "\",\"round\":1,\"turn\":0,"
                + "\"robot\":\"test.A\",\"text\":\""
                + "x".repeat(513) + "\"}");
        assertRejected(dir, lines, "console text");
    }

    private static List<String> schemaV2Recording() {
        List<String> lines = new ArrayList<>(validRecording());
        lines.set(0, lines.get(0).replace("\"battle_started\"",
                "\"battle_started\",\"schemaVersion\":2"));
        return lines;
    }

    private static String consoleLine(String robot, String text) {
        return "{\"type\":\"console\",\"battleId\":\"" + BATTLE_ID
                + "\",\"round\":1,\"turn\":0,\"robot\":\"" + robot
                + "\",\"text\":\"" + text + "\"}";
    }

    private static String paintLine(String robot, int ops) {
        String op = "{\"op\":\"line\",\"x1\":0,\"y1\":0,"
                + "\"x2\":10,\"y2\":10}";
        return "{\"type\":\"paint\",\"battleId\":\"" + BATTLE_ID
                + "\",\"round\":1,\"turn\":0,\"robot\":\"" + robot
                + "\",\"ops\":[" + String.join(",",
                        java.util.Collections.nCopies(ops, op)) + "]}";
    }

    @Test
    void paintCapIsPerRobotNotShared(@TempDir Path dir)
            throws Exception {
        // Issue #152: 30k ops each is inside the documented
        // per-robot cap even though the total is 60k.
        List<String> lines = schemaV2Recording();
        for (int i = 0; i < 300; i++) {
            lines.add(2, paintLine("test.A", 100));
            lines.add(2, paintLine("test.B", 100));
        }
        assertEquals(2, validate(writeRecording(dir, lines),
                CONFIG, stdoutResults()).size());
    }

    @Test
    void paintOverPerRobotCapRejected(@TempDir Path dir)
            throws Exception {
        List<String> lines = schemaV2Recording();
        for (int i = 0; i < 501; i++) {
            lines.add(2, paintLine("test.A", 100));
        }
        assertRejected(dir, lines, "per-robot cap");
    }

    @Test
    void paintPointOutOfBoundsRejected(@TempDir Path dir)
            throws Exception {
        List<String> lines = schemaV2Recording();
        lines.add(2, "{\"type\":\"paint\",\"battleId\":\""
                + BATTLE_ID + "\",\"round\":1,\"turn\":0,"
                + "\"robot\":\"test.A\",\"ops\":[{\"op\":\"polygon\","
                + "\"points\":[[0,0],[20000,10],[10,10]]}]}");
        assertRejected(dir, lines, "point out of bounds");
    }

    @Test
    void consoleBudgetChargesNewlines(@TempDir Path dir)
            throws Exception {
        // 63 full lines + a 448-char line charges exactly
        // 63*513 + 449 = 32,768 with newlines: passes.
        List<String> lines = schemaV2Recording();
        for (int i = 0; i < 63; i++) {
            lines.add(2, consoleLine("test.A", "x".repeat(512)));
        }
        lines.add(2, consoleLine("test.A", "y".repeat(448)));
        assertEquals(2, validate(writeRecording(dir, lines),
                CONFIG, stdoutResults()).size());
        // One more empty line crosses the budget: empty lines are
        // not free (issue #152 empty-console DoS).
        lines.add(2, consoleLine("test.A", ""));
        assertRejected(dir, lines, "per-robot cap");
    }

    @Test
    void validSyntheticRecordingPasses(@TempDir Path dir) throws Exception {
        List<BattleResult> results = validate(
                writeRecording(dir, validRecording()),
                CONFIG, stdoutResults());
        assertEquals(2, results.size());
        assertEquals("test.A", results.get(0).getRobotName());
        assertEquals(72, results.get(0).getScore());
        assertEquals(0, results.get(1).getScore());
    }

    @Test
    void energyCappedShotPowerZeroPasses(@TempDir Path dir) throws Exception {
        // Engine caps shot power at remaining energy; a nearly-dead
        // robot's final shot records power 0.0 and must not fail.
        BattleConfig config = BattleConfig.builder()
                .seed(1).rounds(1).maxTurnsPerRound(1)
                .initialEnergy(0.00004).initialGunHeat(0)
                .build();
        String id = BATTLE_ID.toString();
        List<String> lines = List.of(
                "{\"type\":\"battle_started\",\"battleId\":\"" + id
                        + "\",\"config\":{\"battlefieldWidth\":800,"
                        + "\"battlefieldHeight\":600,\"rounds\":1,"
                        + "\"maxTurnsPerRound\":1,\"gunCoolingRate\":0.1,"
                        + "\"inactivityTime\":450,"
                        + "\"maxConsecutiveDraws\":10,"
                        + "\"initialEnergy\":0.00004,\"robotSize\":36,"
                        + "\"initialGunHeat\":0},"
                        + "\"participants\":[\"test.A\",\"test.B\"]}",
                "{\"type\":\"round_started\",\"battleId\":\"" + id
                        + "\",\"round\":1}",
                "{\"type\":\"shot\",\"battleId\":\"" + id
                        + "\",\"round\":1,\"turn\":0,\"robot\":\"test.A\","
                        + "\"power\":0,\"x\":100,\"y\":100,\"heading\":0}",
                "{\"type\":\"turn\",\"battleId\":\"" + id
                        + "\",\"round\":1,\"turn\":0,\"robots\":["
                        + "{\"name\":\"test.A\",\"alive\":true,\"x\":100,"
                        + "\"y\":100,\"heading\":0,\"gunHeading\":0,"
                        + "\"radarHeading\":0,\"velocity\":0,\"energy\":0,"
                        + "\"gunHeat\":0.9,\"score\":0},"
                        + "{\"name\":\"test.B\",\"alive\":true,\"x\":200,"
                        + "\"y\":200,\"heading\":0,\"gunHeading\":0,"
                        + "\"radarHeading\":0,\"velocity\":0,\"energy\":0,"
                        + "\"gunHeat\":0,\"score\":0}],\"bullets\":["
                        + "{\"owner\":\"test.A\",\"x\":100,\"y\":120,"
                        + "\"prevX\":100,\"prevY\":100,"
                        + "\"heading\":0,\"power\":0}]}",
                "{\"type\":\"round_ended\",\"battleId\":\"" + id
                        + "\",\"round\":1,\"turns\":1,\"winner\":null}",
                "{\"type\":\"battle_ended\",\"battleId\":\"" + id
                        + "\",\"endReason\":\"completed\",\"results\":["
                        + resultJson("test.A", 50, 50, 0, 0, 0, 0, 1, 0)
                        + ","
                        + resultJson("test.B", 50, 50, 0, 0, 0, 0, 1, 0)
                        + "]}");
        List<BattleResult> stdout = List.of(
                new BattleResult(id, "test.A", 50, 50, 0, 0, 0, 0, 1, 0),
                new BattleResult(id, "test.B", 50, 50, 0, 0, 0, 0, 1, 0));
        assertEquals(2, validate(writeRecording(dir, lines),
                config, stdout).size());
    }

    @Test
    void legalInconclusivePasses(@TempDir Path dir) throws Exception {
        BattleConfig config = BattleConfig.builder()
                .seed(1).rounds(5).maxTurnsPerRound(1)
                .maxConsecutiveDraws(2).build();
        List<BattleResult> stdout = List.of(
                new BattleResult(BATTLE_ID.toString(), "test.A",
                        100, 100, 0, 0, 0, 0, 2, 0),
                new BattleResult(BATTLE_ID.toString(), "test.B",
                        100, 100, 0, 0, 0, 0, 2, 0));
        assertEquals(2, validate(
                writeRecording(dir, inconclusiveRecording(2)),
                config, stdout).size());
    }

    @Test
    void tamperedScoreRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.set(lines.size() - 1, lines.get(lines.size() - 1)
                .replace("\"score\":72", "\"score\":999"));
        // Stdout agrees with the tampered recording; recomputation
        // from events is what catches it.
        List<BattleResult> stdout = List.of(
                new BattleResult(BATTLE_ID.toString(), "test.A",
                        999, 50, 10, 10, 0, 0, 1, 0),
                stdoutResults().get(1));
        IOException e = assertThrows(IOException.class, () ->
                validate(writeRecording(dir, lines), CONFIG, stdout));
        assertTrue(e.getMessage().contains("score"), e.getMessage());
    }

    @Test
    void stdoutMismatchRejected(@TempDir Path dir) throws Exception {
        List<BattleResult> stdout = List.of(
                new BattleResult(BATTLE_ID.toString(), "test.A",
                        73, 50, 10, 10, 0, 0, 1, 0),
                stdoutResults().get(1));
        IOException e = assertThrows(IOException.class, () ->
                validate(writeRecording(dir, validRecording()),
                        CONFIG, stdout));
        assertTrue(e.getMessage().contains("stdout"), e.getMessage());
    }

    @Test
    void outOfBoundsPositionRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.replaceAll(line -> line.replace("\"x\":100", "\"x\":900"));
        assertRejected(dir, lines, "outside arena");
    }

    @Test
    void missingBattleEndedRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.remove(lines.size() - 1);
        assertRejected(dir, lines, "battle_ended");
    }

    @Test
    void wrongBattleIdRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.replaceAll(line -> line.replace(BATTLE_ID.toString(),
                "00000000-0000-0000-0000-0000000000bb"));
        assertRejected(dir, lines, "wrong battle");
    }

    @Test
    void nonMonotonicTurnsRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        // Duplicate a turn snapshot: turn 0 twice.
        lines.add(3, lines.get(2));
        assertRejected(dir, lines, "consecutive");
    }

    @Test
    void wrongConfigRejected(@TempDir Path dir) throws Exception {
        BattleConfig other = BattleConfig.builder()
                .seed(42).rounds(10).battlefieldWidth(800)
                .battlefieldHeight(600).initialEnergy(10).build();
        IOException e = assertThrows(IOException.class, () ->
                validate(writeRecording(dir, validRecording()),
                        other, stdoutResults()));
        assertTrue(e.getMessage().contains("rounds"), e.getMessage());
    }

    // --- Anti-cheat probes (adversarial review finding 3) ---

    @Test
    void unlimitedTurnZeroHitsRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        String hit = "{\"type\":\"bullet_hit\",\"battleId\":\"" + BATTLE_ID
                + "\",\"round\":1,\"turn\":0,\"shooter\":\"test.A\","
                + "\"victim\":\"test.B\",\"power\":3,\"damage\":16,"
                + "\"victimEnergy\":0}";
        for (int i = 0; i < 5; i++) {
            lines.add(2, hit);
        }
        assertRejected(dir, lines, "unmatched shot");
    }

    @Test
    void teleportRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        int lastTurn = lines.size() - 3;
        lines.set(lastTurn, lines.get(lastTurn)
                .replaceFirst("\"x\":100", "\"x\":500"));
        assertRejected(dir, lines, "position delta");
    }

    @Test
    void turnSkipRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.remove(7); // the turn-5 snapshot
        assertRejected(dir, lines, "consecutive");
    }

    @Test
    void deathWithoutDamageRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.add(2, "{\"type\":\"death\",\"battleId\":\"" + BATTLE_ID
                + "\",\"round\":1,\"turn\":0,\"robot\":\"test.B\","
                + "\"killer\":\"test.A\",\"cause\":\"bullet\"}");
        assertRejected(dir, lines, "without its cause event");
    }

    @Test
    void swappedParticipantsRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.set(0, lines.get(0).replace(
                "\"participants\":[\"test.A\",\"test.B\"]",
                "\"participants\":[\"test.B\",\"test.A\"]"));
        assertRejected(dir, lines, "participant 0");
    }

    @Test
    void swappedResultsRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.set(lines.size() - 1,
                "{\"type\":\"battle_ended\",\"battleId\":\"" + BATTLE_ID
                        + "\",\"endReason\":\"completed\",\"results\":["
                        + resultJson("test.B", 0, 0, 0, 0, 0, 0, 0, 1)
                        + ","
                        + resultJson("test.A", 72, 50, 10, 10, 0, 0, 1, 0)
                        + "]}");
        assertRejected(dir, lines, "result 0");
    }

    @Test
    void earlyInconclusiveRejected(@TempDir Path dir) throws Exception {
        BattleConfig config = BattleConfig.builder()
                .seed(1).rounds(5).maxTurnsPerRound(1)
                .maxConsecutiveDraws(10).build();
        List<BattleResult> stdout = List.of(
                new BattleResult(BATTLE_ID.toString(), "test.A",
                        100, 100, 0, 0, 0, 0, 2, 0),
                new BattleResult(BATTLE_ID.toString(), "test.B",
                        100, 100, 0, 0, 0, 0, 2, 0));
        IOException e = assertThrows(IOException.class, () ->
                validate(writeRecording(dir, inconclusiveRecording(10)),
                        config, stdout));
        assertTrue(e.getMessage().contains("consecutive drawn"),
                e.getMessage());
    }

    @Test
    void completedWithMatchKilledRejected(@TempDir Path dir)
            throws Exception {
        List<String> lines = validRecording();
        lines.add(lines.size() - 1,
                "{\"type\":\"match_killed\",\"battleId\":\"" + BATTLE_ID
                        + "\",\"round\":1,\"turn\":31,"
                        + "\"reason\":\"inconclusive\"}");
        assertRejected(dir, lines, "match_killed");
    }

    @Test
    void intOverflowRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.set(lines.size() - 1, lines.get(lines.size() - 1)
                .replace("\"score\":72", "\"score\":9999999999"));
        assertRejected(dir, lines, "int range");
    }

    @Test
    void hotGunShotRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.add(2, "{\"type\":\"shot\",\"battleId\":\"" + BATTLE_ID
                + "\",\"round\":1,\"turn\":0,\"robot\":\"test.A\","
                + "\"power\":2,\"x\":100,\"y\":100,\"heading\":0}");
        assertRejected(dir, lines, "hot gun");
    }

    @Test
    void victimEnergyDiscontinuityRejected(@TempDir Path dir)
            throws Exception {
        List<String> lines = validRecording();
        lines.replaceAll(line -> line.replace(
                "\"victimEnergy\":0", "\"victimEnergy\":50"));
        assertRejected(dir, lines, "victimEnergy");
    }

    @Test
    void energyIncreaseRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        int turn5 = 2 + 5;
        lines.set(turn5, lines.get(turn5).replaceFirst(
                "\"energy\":10.0000", "\"energy\":15.0000"));
        assertRejected(dir, lines, "energy");
    }

    // --- Issue #156 validator residuals ---

    @Test
    void residuals156FabricationsRejected(@TempDir Path dir)
            throws Exception {
        // Bullet heading east cannot hit the victim to the north.
        List<String> lines = validRecording();
        lines.replaceAll(line -> line.contains("\"type\":\"shot\"")
                ? line.replace("\"heading\":0", "\"heading\":90") : line);
        assertRejected(dir, lines, "trajectory");

        // Unknown fields are rejected, not ignored.
        lines = validRecording();
        lines.replaceAll(line -> line.contains("\"type\":\"shot\"")
                ? line.replace("\"heading\":0}",
                        "\"heading\":0,\"evil\":1}") : line);
        assertRejected(dir, lines, "unknown field");

        // Wall hit in mid-arena.
        lines = validRecording();
        lines.add(2, "{\"type\":\"wall_hit\",\"battleId\":\"" + BATTLE_ID
                + "\",\"round\":1,\"turn\":0,\"robot\":\"test.A\","
                + "\"damage\":0}");
        assertRejected(dir, lines, "not on a wall");

        // Spawn inside the spawn margin.
        lines = validRecording();
        lines.set(2, lines.get(2).replaceFirst(
                "\"x\":100", "\"x\":20"));
        assertRejected(dir, lines, "spawn");

        // Scan outside the radar sweep arc (radar pointing south,
        // target due north).
        lines = validRecording();
        lines.add(2, "{\"type\":\"scan\",\"battleId\":\"" + BATTLE_ID
                + "\",\"round\":1,\"turn\":0,\"scanner\":\"test.A\","
                + "\"target\":\"test.B\",\"distance\":40}");
        lines.set(3, lines.get(3).replaceFirst(
                "\"radarHeading\":0",
                "\"radarHeading\":180,\"prevRadarHeading\":180"));
        assertRejected(dir, lines, "outside radar sweep");

        // participantDetails must bind to the participants.
        lines = validRecording();
        lines.set(0, lines.get(0).replace("\"participants\":",
                "\"participantDetails\":[{\"name\":\"test.A\","
                        + "\"version\":\"9\",\"displayName\":\"test.A\"},"
                        + "{\"name\":\"test.B\",\"version\":null,"
                        + "\"displayName\":\"test.B\"}],"
                        + "\"participants\":"));
        assertRejected(dir, lines, "displayName");

        // Empty paint / second debug_properties in one round.
        lines = schemaV2Recording();
        lines.add(2, "{\"type\":\"paint\",\"battleId\":\"" + BATTLE_ID
                + "\",\"round\":1,\"turn\":0,\"robot\":\"test.A\","
                + "\"ops\":[]}");
        assertRejected(dir, lines, "empty");
        lines = schemaV2Recording();
        String debug = "{\"type\":\"debug_properties\",\"battleId\":\""
                + BATTLE_ID + "\",\"round\":1,\"turn\":0,"
                + "\"robot\":\"test.A\",\"properties\":{\"k\":\"v\"}}";
        lines.add(2, debug);
        lines.add(2, debug);
        assertRejected(dir, lines, "debug_properties events over");
    }

    // --- Real engine recordings ---

    /** A robot that drives and fires on scan, like the smoke bots. */
    public static class DuelRobot extends Robot {
        @Override
        public void run() {
            while (true) {
                ahead(100);
                turnGunRight(360);
            }
        }

        @Override
        public void onScannedRobot(ScannedRobotEvent event) {
            fire(2);
        }
    }

    public static class IdleRobot extends Robot {
        @Override
        public void run() {
            while (true) {
                doNothing();
            }
        }
    }

    /** Advanced robot that drives into walls (wall damage applies). */
    public static class WallRobot extends AdvancedRobot {
        @Override
        public void run() {
            while (true) {
                ahead(10000);
                turnRight(90);
            }
        }
    }

    /** Advanced robot that rams whatever it scans. */
    public static class RamRobot extends AdvancedRobot {
        @Override
        public void run() {
            while (true) {
                turnGunRight(360);
            }
        }

        @Override
        public void onScannedRobot(ScannedRobotEvent event) {
            turnRight(event.getBearing());
            ahead(event.getDistance() + 60);
        }
    }

    private List<BattleResult> runRealBattle(Path dir, BattleConfig config,
                                             String nameA, Robot robotA,
                                             String nameB, Robot robotB)
            throws Exception {
        Path recordingFile = dir.resolve("real.jsonl");
        List<lucasslf.battle_engine.BattleResult> engineResults;
        try (JsonLinesRecordingWriter recording =
                     new JsonLinesRecordingWriter(recordingFile)) {
            BattleEngine engine = new BattleEngine(BATTLE_ID, config,
                    recording);
            engineResults = engine.runBattle(List.of(
                    RobotSpec.fromInstance(nameA, robotA),
                    RobotSpec.fromInstance(nameB, robotB)));
        }
        List<BattleResult> stdout = engineResults.stream()
                .map(BattleManager::toBattleResult).toList();
        List<BattleResult> validated = RecordingValidator.validate(
                recordingFile, BATTLE_ID, config,
                List.of(nameA, nameB), stdout);
        assertEquals(stdout.get(0).getScore(), validated.get(0).getScore());
        assertEquals(stdout.get(1).getScore(), validated.get(1).getScore());
        return validated;
    }

    @Test
    void realEngineRecordingPasses(@TempDir Path dir) throws Exception {
        BattleConfig config = BattleConfig.builder()
                .seed(7).rounds(3).build();
        List<BattleResult> validated = runRealBattle(dir, config,
                "test.Duel", new DuelRobot(),
                "test.Idle", new IdleRobot());
        assertEquals(2, validated.size());
    }

    @Test
    void realShooterVsShooterPasses(@TempDir Path dir) throws Exception {
        BattleConfig config = BattleConfig.builder()
                .seed(11).rounds(2).build();
        runRealBattle(dir, config,
                "test.DuelA", new DuelRobot(),
                "test.DuelB", new DuelRobot());
    }

    @Test
    void realCappedDrawPasses(@TempDir Path dir) throws Exception {
        BattleConfig config = BattleConfig.builder()
                .seed(4).rounds(2).maxTurnsPerRound(50).build();
        List<BattleResult> validated = runRealBattle(dir, config,
                "test.IdleA", new IdleRobot(),
                "test.IdleB", new IdleRobot());
        assertEquals(100, validated.get(0).getScore());
        assertEquals(2, validated.get(0).getFirsts());
    }

    @Test
    void realInactivityDrainInconclusivePasses(@TempDir Path dir)
            throws Exception {
        // Idle pair: drain starts after inactivityTime, both die
        // the same turn, drawn rounds kill the match inconclusive.
        BattleConfig config = BattleConfig.builder()
                .seed(3).rounds(5).maxConsecutiveDraws(2)
                .inactivityTime(10).initialEnergy(5).build();
        List<BattleResult> validated = runRealBattle(dir, config,
                "test.IdleA", new IdleRobot(),
                "test.IdleB", new IdleRobot());
        assertEquals(2, validated.get(0).getFirsts());
        String recording = Files.readString(
                dir.resolve("real.jsonl"), StandardCharsets.UTF_8);
        assertTrue(recording.contains("\"match_killed\""), recording);
        assertTrue(recording.contains("\"inactivity\""), recording);
    }

    @Test
    void realWallCrashPasses(@TempDir Path dir) throws Exception {
        BattleConfig config = BattleConfig.builder()
                .seed(5).rounds(1).initialEnergy(20).build();
        runRealBattle(dir, config,
                "test.Wall", new WallRobot(),
                "test.Idle", new IdleRobot());
        String recording = Files.readString(
                dir.resolve("real.jsonl"), StandardCharsets.UTF_8);
        assertTrue(recording.contains("\"wall_hit\""),
                "scenario must exercise wall hits");
    }

    @Test
    void realRamPasses(@TempDir Path dir) throws Exception {
        BattleConfig config = BattleConfig.builder()
                .seed(9).rounds(1).build();
        runRealBattle(dir, config,
                "test.Ram", new RamRobot(),
                "test.Idle", new IdleRobot());
        String recording = Files.readString(
                dir.resolve("real.jsonl"), StandardCharsets.UTF_8);
        assertTrue(recording.contains("\"robot_hit\""),
                "scenario must exercise robot collisions");
    }

    // #104 chunked line reader: chunk-spanning lines, blank lines,
    // final line without newline, and the line-length cap.
    @Test
    void boundedLineReaderSpansChunksAndCapsLines() throws Exception {
        String longLine = "x".repeat(200_000);
        String content = "first\n\n  \t\n" + longLine + "\nlast-no-newline";
        RecordingValidator.BoundedLineReader reader =
                new RecordingValidator.BoundedLineReader(
                        new java.io.ByteArrayInputStream(
                                content.getBytes(StandardCharsets.UTF_8)));
        int length = reader.readLine();
        assertEquals("first", new String(reader.lineBytes(), 0, length,
                StandardCharsets.UTF_8));
        length = reader.readLine();
        assertEquals(0, length);
        assertTrue(reader.isBlank(length));
        length = reader.readLine();
        assertTrue(reader.isBlank(length));
        length = reader.readLine();
        assertEquals(longLine, new String(reader.lineBytes(), 0, length,
                StandardCharsets.UTF_8));
        length = reader.readLine();
        assertEquals("last-no-newline", new String(reader.lineBytes(), 0,
                length, StandardCharsets.UTF_8));
        assertEquals(-1, reader.readLine());

        RecordingValidator.BoundedLineReader oversized =
                new RecordingValidator.BoundedLineReader(
                        new java.io.ByteArrayInputStream(
                                ("y".repeat(
                                        RecordingValidator.MAX_LINE_BYTES + 1)
                                        + "\n").getBytes(
                                        StandardCharsets.UTF_8)));
        IOException e = assertThrows(IOException.class,
                oversized::readLine);
        assertTrue(e.getMessage().contains("exceeds"), e.getMessage());
    }
}
