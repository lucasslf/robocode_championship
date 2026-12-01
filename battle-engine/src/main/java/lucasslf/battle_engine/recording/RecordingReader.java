package lucasslf.battle_engine.recording;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal replay reader for the engine's JSON-Lines recordings (slice 9:
 * the watchability check). It steps through a recording event by event
 * and reconstructs the battle: participants, rounds, per-turn robot
 * state, and the final results. No UI — this is the proof that a
 * recording holds everything needed to replay a battle, and the
 * starting point for the viewer (a later deliverable).
 *
 * <p>Zero dependencies, like the rest of the engine: the JSON is
 * parsed with a small field extractor, not a JSON library. Recordings
 * are written by the engine itself, so the shapes are known; anything
 * that does not match them is a corrupt recording and fails loudly
 * instead of replaying garbage.
 *
 * <p>Validation performed while replaying: the first event is
 * {@code battle_started}; turn numbers strictly increase within a
 * round; rounds never decrease; a {@code battle_ended} event is the
 * last event and its results cover every participant.
 */
public final class RecordingReader {

    /** One robot's state as of the last turn event replayed. */
    public static final class RobotState {
        public final String name;
        public final boolean alive;
        public final double x;
        public final double y;
        public final double heading;
        public final double gunHeading;
        public final double radarHeading;
        public final double velocity;
        public final double energy;
        public final double gunHeat;
        public final double score;

        RobotState(String name, boolean alive, double x, double y, double heading,
                   double gunHeading, double radarHeading, double velocity,
                   double energy, double gunHeat, double score) {
            this.name = name;
            this.alive = alive;
            this.x = x;
            this.y = y;
            this.heading = heading;
            this.gunHeading = gunHeading;
            this.radarHeading = radarHeading;
            this.velocity = velocity;
            this.energy = energy;
            this.gunHeat = gunHeat;
            this.score = score;
        }
    }

    /** One robot's final result, from the {@code battle_ended} event. */
    public static final class Result {
        public final String robotName;
        public final int score;
        public final int survival;
        public final int survivalBonus;
        public final int bulletDamage;
        public final int ramDamageTimes2;
        public final int ramBonus;
        public final int firsts;
        public final int seconds;

        Result(String robotName, int score, int survival, int survivalBonus,
               int bulletDamage, int ramDamageTimes2, int ramBonus,
               int firsts, int seconds) {
            this.robotName = robotName;
            this.score = score;
            this.survival = survival;
            this.survivalBonus = survivalBonus;
            this.bulletDamage = bulletDamage;
            this.ramDamageTimes2 = ramDamageTimes2;
            this.ramBonus = ramBonus;
            this.firsts = firsts;
            this.seconds = seconds;
        }
    }

    /** A fully replayed battle. */
    public static final class Replay {
        public final String battleId;
        /** Raw config JSON from the battle_started event. */
        public final String configJson;
        public final List<String> participants;
        /** Rounds seen (round_started events). */
        public final int rounds;
        /** Turn events replayed. */
        public final long turns;
        /** "completed", "inactive" or "inconclusive". */
        public final String endReason;
        /** Final results by robot name, from battle_ended. */
        public final Map<String, Result> results;
        /** Each robot's state as of the last turn event. */
        public final Map<String, RobotState> lastStates;
        public final long events;

        Replay(String battleId, String configJson, List<String> participants,
               int rounds, long turns, String endReason,
               Map<String, Result> results, Map<String, RobotState> lastStates,
               long events) {
            this.battleId = battleId;
            this.configJson = configJson;
            this.participants = participants;
            this.rounds = rounds;
            this.turns = turns;
            this.endReason = endReason;
            this.results = results;
            this.lastStates = lastStates;
            this.events = events;
        }
    }

    private RecordingReader() {
    }

    /**
     * Replays a recording file. Throws {@link IllegalStateException}
     * if the recording is malformed or internally inconsistent.
     */
    public static Replay replay(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        String battleId = null;
        String configJson = null;
        List<String> participants = null;
        int rounds = 0;
        long turns = 0;
        String endReason = null;
        Map<String, Result> results = new LinkedHashMap<>();
        Map<String, RobotState> lastStates = new LinkedHashMap<>();
        int currentRound = 0;
        long lastTurn = -1;
        boolean sawBattleEnded = false;

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            String type = stringField(line, "type");
            if (type == null) {
                throw new IllegalStateException("line " + (i + 1) + ": no \"type\" field");
            }
            if (sawBattleEnded) {
                throw new IllegalStateException("line " + (i + 1) + ": event after battle_ended");
            }
            switch (type) {
                case "battle_started" -> {
                    if (battleId != null) {
                        throw new IllegalStateException("line " + (i + 1) + ": second battle_started");
                    }
                    battleId = stringField(line, "battleId");
                    configJson = objectField(line, "config");
                    participants = stringArrayField(line, "participants");
                    if (battleId == null || participants == null || participants.isEmpty()) {
                        throw new IllegalStateException("line " + (i + 1) + ": battle_started without battleId/participants");
                    }
                }
                case "round_started" -> {
                    if (battleId == null) {
                        throw new IllegalStateException("line " + (i + 1) + ": round_started before battle_started");
                    }
                    Number roundNumber = numberField(line, "round");
                    if (roundNumber == null) {
                        throw new IllegalStateException("line " + (i + 1) + ": round_started without a round");
                    }
                    int round = roundNumber.intValue();
                    if (round <= currentRound) {
                        throw new IllegalStateException("line " + (i + 1) + ": rounds must increase (saw " + round + " after " + currentRound + ")");
                    }
                    currentRound = round;
                    lastTurn = -1;
                    rounds++;
                }
                case "turn" -> {
                    if (currentRound == 0) {
                        throw new IllegalStateException("line " + (i + 1) + ": turn before any round_started");
                    }
                    int round = numberFieldChecked(line, "round", i).intValue();
                    long turn = numberFieldChecked(line, "turn", i).longValue();
                    if (round != currentRound) {
                        throw new IllegalStateException("line " + (i + 1) + ": turn for round " + round + " while in round " + currentRound);
                    }
                    if (turn <= lastTurn) {
                        throw new IllegalStateException("line " + (i + 1) + ": turns must increase within a round (saw " + turn + " after " + lastTurn + ")");
                    }
                    lastTurn = turn;
                    turns++;
                    List<String> robotJsons = objectArrayField(line, "robots");
                    if (robotJsons == null) {
                        throw new IllegalStateException("line " + (i + 1) + ": turn without a robots array");
                    }
                    for (String robotJson : robotJsons) {
                        RobotState state = new RobotState(
                                stringField(robotJson, "name"),
                                booleanField(robotJson, "alive"),
                                numberFieldChecked(robotJson, "x", i).doubleValue(),
                                numberFieldChecked(robotJson, "y", i).doubleValue(),
                                numberFieldChecked(robotJson, "heading", i).doubleValue(),
                                numberFieldChecked(robotJson, "gunHeading", i).doubleValue(),
                                numberFieldChecked(robotJson, "radarHeading", i).doubleValue(),
                                numberFieldChecked(robotJson, "velocity", i).doubleValue(),
                                numberFieldChecked(robotJson, "energy", i).doubleValue(),
                                numberFieldChecked(robotJson, "gunHeat", i).doubleValue(),
                                numberFieldChecked(robotJson, "score", i).doubleValue());
                        if (state.name == null) {
                            throw new IllegalStateException("line " + (i + 1) + ": turn robot without a name");
                        }
                        lastStates.put(state.name, state);
                    }
                }
                case "battle_ended" -> {
                    if (battleId == null) {
                        throw new IllegalStateException("line " + (i + 1) + ": battle_ended before battle_started");
                    }
                    endReason = stringField(line, "endReason");
                    List<String> resultJsons = objectArrayField(line, "results");
                    if (resultJsons == null) {
                        throw new IllegalStateException("line " + (i + 1) + ": battle_ended without a results array");
                    }
                    for (String resultJson : resultJsons) {
                        Result result = new Result(
                                stringField(resultJson, "robotName"),
                                numberFieldChecked(resultJson, "score", i).intValue(),
                                numberFieldChecked(resultJson, "survival", i).intValue(),
                                numberFieldChecked(resultJson, "survivalBonus", i).intValue(),
                                numberFieldChecked(resultJson, "bulletDamage", i).intValue(),
                                numberFieldChecked(resultJson, "ramDamageTimes2", i).intValue(),
                                numberFieldChecked(resultJson, "ramBonus", i).intValue(),
                                numberFieldChecked(resultJson, "firsts", i).intValue(),
                                numberFieldChecked(resultJson, "seconds", i).intValue());
                        if (result.robotName == null) {
                            throw new IllegalStateException("line " + (i + 1) + ": battle_ended result without a robotName");
                        }
                        results.put(result.robotName, result);
                    }
                    if (!results.keySet().containsAll(participants)) {
                        throw new IllegalStateException("line " + (i + 1) + ": battle_ended results do not cover every participant");
                    }
                    sawBattleEnded = true;
                }
                default -> {
                    // All other event types (shot, bullet_hit, scan, ...)
                    // carry no replay state; they are counted, not parsed.
                }
            }
        }
        if (battleId == null) {
            throw new IllegalStateException("no battle_started event in recording");
        }
        if (!sawBattleEnded) {
            throw new IllegalStateException("no battle_ended event in recording");
        }
        return new Replay(battleId, configJson, participants, rounds, turns,
                endReason, results, lastStates, lines.size());
    }

    /** CLI entry point: replay a recording and print a summary. */
    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("usage: RecordingReader <recording.jsonl>");
            System.exit(1);
        }
        Replay replay = replay(Path.of(args[0]));
        System.out.println("battle " + replay.battleId);
        System.out.println("participants: " + String.join(", ", replay.participants));
        System.out.println("rounds: " + replay.rounds + ", turns: " + replay.turns
                + ", events: " + replay.events + ", end: " + replay.endReason);
        for (String name : replay.participants) {
            Result r = replay.results.get(name);
            RobotState s = replay.lastStates.get(name);
            System.out.println(name + ": score=" + r.score + " survival=" + r.survival
                    + " bulletDamage=" + r.bulletDamage + " firsts=" + r.firsts
                    + " seconds=" + r.seconds + " | last turn: x=" + s.x + " y=" + s.y
                    + " energy=" + s.energy);
        }
    }

    // --- minimal JSON field extraction (recordings are engine-written) ---

    /** The numeric value of a top-level "field":number; fails loudly if absent. */
    private static Number numberFieldChecked(String json, String field, int lineIndex) {
        Number value = numberField(json, field);
        if (value == null) {
            throw new IllegalStateException("line " + (lineIndex + 1) + ": no numeric \"" + field + "\" field");
        }
        return value;
    }

    /** The string value of a top-level "field":"..." in a JSON object, or null. */
    static String stringField(String json, String field) {
        int valueStart = valueStart(json, field);
        if (valueStart < 0 || valueStart >= json.length() || json.charAt(valueStart) != '"') {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = valueStart + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(++i);
                switch (next) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    default -> sb.append(next);
                }
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    /** The numeric value of a top-level "field":number, or null. */
    static Number numberField(String json, String field) {
        int valueStart = valueStart(json, field);
        if (valueStart < 0) {
            return null;
        }
        int end = valueStart;
        while (end < json.length() && "-+0123456789.eE".indexOf(json.charAt(end)) >= 0) {
            end++;
        }
        if (end == valueStart) {
            return null;
        }
        String raw = json.substring(valueStart, end);
        try {
            return raw.contains(".") || raw.contains("e") || raw.contains("E")
                    ? Double.parseDouble(raw) : Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The boolean value of a top-level "field":true/false, or false. */
    static boolean booleanField(String json, String field) {
        int valueStart = valueStart(json, field);
        return valueStart >= 0 && json.startsWith("true", valueStart);
    }

    /** The raw JSON of a top-level "field":{...} object, or null. */
    static String objectField(String json, String field) {
        int valueStart = valueStart(json, field);
        if (valueStart < 0 || valueStart >= json.length() || json.charAt(valueStart) != '{') {
            return null;
        }
        return balanced(json, valueStart, '{', '}');
    }

    /** The string values of a top-level "field":["...", ...] array. */
    static List<String> stringArrayField(String json, String field) {
        int valueStart = valueStart(json, field);
        if (valueStart < 0 || valueStart >= json.length() || json.charAt(valueStart) != '[') {
            return null;
        }
        String array = balanced(json, valueStart, '[', ']');
        List<String> values = new ArrayList<>();
        for (int i = 1; i < array.length() - 1; i++) {
            if (array.charAt(i) == '"') {
                int end = i + 1;
                StringBuilder sb = new StringBuilder();
                while (end < array.length() && array.charAt(end) != '"') {
                    if (array.charAt(end) == '\\' && end + 1 < array.length()) {
                        end++;
                    }
                    sb.append(array.charAt(end++));
                }
                values.add(sb.toString());
                i = end;
            }
        }
        return values;
    }

    /** The raw JSON objects of a top-level "field":[{...}, ...] array. */
    static List<String> objectArrayField(String json, String field) {
        int valueStart = valueStart(json, field);
        if (valueStart < 0 || valueStart >= json.length() || json.charAt(valueStart) != '[') {
            return null;
        }
        String array = balanced(json, valueStart, '[', ']');
        List<String> objects = new ArrayList<>();
        int depth = 0;
        int start = -1;
        for (int i = 0; i < array.length(); i++) {
            char c = array.charAt(i);
            if (c == '{') {
                if (depth == 0) {
                    start = i;
                }
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0 && start >= 0) {
                    objects.add(array.substring(start, i + 1));
                    start = -1;
                }
            }
        }
        return objects;
    }

    /** Index of the value of a top-level "field": in a JSON object, or -1. */
    private static int valueStart(String json, String field) {
        String key = "\"" + field + "\":";
        int keyAt = json.indexOf(key);
        return keyAt < 0 ? -1 : keyAt + key.length();
    }

    /** The balanced {...} or [...] starting at index, or null if unbalanced. */
    private static String balanced(String json, int start, char open, char close) {
        int depth = 0;
        boolean inString = false;
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == open) {
                depth++;
            } else if (c == close) {
                depth--;
                if (depth == 0) {
                    return json.substring(start, i + 1);
                }
            }
        }
        return null;
    }
}
