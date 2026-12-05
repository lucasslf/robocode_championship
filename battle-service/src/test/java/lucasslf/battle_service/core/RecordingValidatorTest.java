package lucasslf.battle_service.core;

import lucasslf.battle_engine.BattleConfig;
import lucasslf.battle_engine.BattleEngine;
import lucasslf.battle_engine.RobotSpec;
import lucasslf.battle_engine.recording.JsonLinesRecordingWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import robocode.Robot;
import robocode.ScannedRobotEvent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Battle-runner slice 2: the supervisor validates the sandbox
 * recording and recomputes scores from events. Synthetic
 * recordings cover the tamper cases; a real engine recording
 * (generated in-test, no fixture files) must pass.
 */
class RecordingValidatorTest {

    private static final UUID BATTLE_ID =
            UUID.fromString("00000000-0000-0000-0000-0000000000aa");
    private static final BattleConfig CONFIG = BattleConfig.builder()
            .seed(42).rounds(1).battlefieldWidth(800).battlefieldHeight(600)
            .build();

    /**
     * One round: A shoots B for 10 (power 2), B dies by bullet,
     * A wins. A: survival 50 + bonus 10 + bullet 10 + bullet kill
     * bonus 2 = 72, firsts 1. B: 0, seconds 1.
     */
    private static List<String> validRecording() {
        String id = BATTLE_ID.toString();
        return new ArrayList<>(List.of(
                "{\"type\":\"battle_started\",\"battleId\":\"" + id + "\","
                        + "\"config\":{\"battlefieldWidth\":800,"
                        + "\"battlefieldHeight\":600,\"rounds\":1,\"seed\":42,"
                        + "\"initialEnergy\":100,\"robotSize\":36},"
                        + "\"participants\":[\"test.A\",\"test.B\"]}",
                "{\"type\":\"round_started\",\"battleId\":\"" + id
                        + "\",\"round\":1}",
                "{\"type\":\"bullet_hit\",\"battleId\":\"" + id
                        + "\",\"round\":1,\"turn\":0,\"shooter\":\"test.A\","
                        + "\"victim\":\"test.B\",\"power\":2,\"damage\":10,"
                        + "\"victimEnergy\":0}",
                "{\"type\":\"death\",\"battleId\":\"" + id
                        + "\",\"round\":1,\"turn\":0,\"robot\":\"test.B\","
                        + "\"killer\":\"test.A\",\"cause\":\"bullet\"}",
                "{\"type\":\"turn\",\"battleId\":\"" + id
                        + "\",\"round\":1,\"turn\":0,\"robots\":["
                        + "{\"name\":\"test.A\",\"alive\":true,\"x\":100,\"y\":100,"
                        + "\"heading\":0,\"gunHeading\":0,\"radarHeading\":0,"
                        + "\"velocity\":0,\"energy\":100,\"gunHeat\":2.9,"
                        + "\"score\":12},"
                        + "{\"name\":\"test.B\",\"alive\":false,\"x\":200,\"y\":200,"
                        + "\"heading\":0,\"gunHeading\":0,\"radarHeading\":0,"
                        + "\"velocity\":0,\"energy\":0,\"gunHeat\":2.9,"
                        + "\"score\":0}],\"bullets\":[]}",
                "{\"type\":\"round_ended\",\"battleId\":\"" + id
                        + "\",\"round\":1,\"turns\":1,\"winner\":\"test.A\"}",
                "{\"type\":\"battle_ended\",\"battleId\":\"" + id
                        + "\",\"endReason\":\"completed\",\"results\":["
                        + resultJson("test.A", 72, 50, 10, 10, 0, 0, 1, 0)
                        + ","
                        + resultJson("test.B", 0, 0, 0, 0, 0, 0, 0, 1)
                        + "]}"));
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

    @Test
    void energyCappedShotPowerZeroPasses(@TempDir Path dir) throws Exception {
        // Engine caps shot power at remaining energy; a nearly-dead
        // robot's final shot records power 0.0 and must not fail.
        List<String> lines = validRecording();
        lines.add(2, "{\"type\":\"shot\",\"battleId\":\"" + BATTLE_ID
                + "\",\"round\":1,\"turn\":0,\"robot\":\"test.B\","
                + "\"power\":0,\"x\":200,\"y\":200,\"heading\":0}");
        assertEquals(2, RecordingValidator.validate(
                writeRecording(dir, lines),
                BATTLE_ID, CONFIG, stdoutResults()).size());
    }

    @Test
    void validSyntheticRecordingPasses(@TempDir Path dir) throws Exception {
        List<BattleResult> results = RecordingValidator.validate(
                writeRecording(dir, validRecording()),
                BATTLE_ID, CONFIG, stdoutResults());
        assertEquals(2, results.size());
        assertEquals("test.A", results.get(0).getRobotName());
        assertEquals(72, results.get(0).getScore());
        assertEquals(0, results.get(1).getScore());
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
                RecordingValidator.validate(writeRecording(dir, lines),
                        BATTLE_ID, CONFIG, stdout));
        assertTrue(e.getMessage().contains("score"), e.getMessage());
    }

    @Test
    void stdoutMismatchRejected(@TempDir Path dir) throws Exception {
        List<BattleResult> stdout = List.of(
                new BattleResult(BATTLE_ID.toString(), "test.A",
                        73, 50, 10, 10, 0, 0, 1, 0),
                stdoutResults().get(1));
        IOException e = assertThrows(IOException.class, () ->
                RecordingValidator.validate(
                        writeRecording(dir, validRecording()),
                        BATTLE_ID, CONFIG, stdout));
        assertTrue(e.getMessage().contains("stdout"), e.getMessage());
    }

    @Test
    void outOfBoundsPositionRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.replaceAll(line -> line.replace("\"x\":100", "\"x\":900"));
        IOException e = assertThrows(IOException.class, () ->
                RecordingValidator.validate(writeRecording(dir, lines),
                        BATTLE_ID, CONFIG, stdoutResults()));
        assertTrue(e.getMessage().contains("outside arena"), e.getMessage());
    }

    @Test
    void missingBattleEndedRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.remove(lines.size() - 1);
        IOException e = assertThrows(IOException.class, () ->
                RecordingValidator.validate(writeRecording(dir, lines),
                        BATTLE_ID, CONFIG, stdoutResults()));
        assertTrue(e.getMessage().contains("battle_ended"), e.getMessage());
    }

    @Test
    void wrongBattleIdRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        lines.replaceAll(line -> line.replace(BATTLE_ID.toString(),
                "00000000-0000-0000-0000-0000000000bb"));
        IOException e = assertThrows(IOException.class, () ->
                RecordingValidator.validate(writeRecording(dir, lines),
                        BATTLE_ID, CONFIG, stdoutResults()));
        assertTrue(e.getMessage().contains("wrong battle"), e.getMessage());
    }

    @Test
    void nonMonotonicTurnsRejected(@TempDir Path dir) throws Exception {
        List<String> lines = validRecording();
        // Duplicate the turn snapshot: turn 0 twice.
        lines.add(5, lines.get(4));
        IOException e = assertThrows(IOException.class, () ->
                RecordingValidator.validate(writeRecording(dir, lines),
                        BATTLE_ID, CONFIG, stdoutResults()));
        assertTrue(e.getMessage().contains("strictly increase"),
                e.getMessage());
    }

    @Test
    void wrongConfigRejected(@TempDir Path dir) throws Exception {
        BattleConfig other = BattleConfig.builder()
                .seed(42).rounds(10).battlefieldWidth(800)
                .battlefieldHeight(600).build();
        IOException e = assertThrows(IOException.class, () ->
                RecordingValidator.validate(
                        writeRecording(dir, validRecording()),
                        BATTLE_ID, other, stdoutResults()));
        assertTrue(e.getMessage().contains("rounds"), e.getMessage());
    }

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

    @Test
    void realEngineRecordingPasses(@TempDir Path dir) throws Exception {
        BattleConfig config = BattleConfig.builder()
                .seed(7).rounds(3).build();
        Path recordingFile = dir.resolve("real.jsonl");
        List<lucasslf.battle_engine.BattleResult> engineResults;
        try (JsonLinesRecordingWriter recording =
                     new JsonLinesRecordingWriter(recordingFile)) {
            BattleEngine engine = new BattleEngine(BATTLE_ID, config, recording);
            engineResults = engine.runBattle(List.of(
                    RobotSpec.fromInstance("test.Duel", new DuelRobot()),
                    RobotSpec.fromInstance("test.Idle", new IdleRobot())));
        }
        List<BattleResult> stdout = engineResults.stream()
                .map(BattleManager::toBattleResult).toList();
        List<BattleResult> validated = RecordingValidator.validate(
                recordingFile, BATTLE_ID, config, stdout);
        assertEquals(2, validated.size());
        assertEquals(stdout.get(0).getScore(), validated.get(0).getScore());
        assertEquals(stdout.get(1).getScore(), validated.get(1).getScore());
    }
}
