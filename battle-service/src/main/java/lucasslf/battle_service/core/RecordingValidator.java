package lucasslf.battle_service.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lucasslf.battle_engine.BattleConfig;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Battle-runner slice 2 (docs/battle-runner-service.md migration
 * step 2): the trusted supervisor validates the sandbox recording
 * before accepting any result, and recomputes the scores from the
 * recording events instead of trusting sandbox stdout.
 *
 * <p>What is checked, streaming line by line with hard caps on
 * bytes, line length, event count, and wall time:
 * <ul>
 *   <li>Structure: exactly one {@code battle_started} (first) and
 *       one {@code battle_ended} (last); every event carries the
 *       expected battleId; the recorded config matches the config
 *       the supervisor asked for (rounds, arena, initial energy,
 *       robot size); rounds run 1..N in sequence, each closed by
 *       {@code round_ended}; a completed battle plays every round,
 *       an inconclusive one stops early.</li>
 *   <li>Turns: turn numbers strictly increase within a round,
 *       every robot appears in every turn snapshot, positions are
 *       inside the arena, energy is within [0, initial + maximum
 *       bullet-hit bonuses earned so far] (energy has no fixed cap:
 *       hit bonuses can push it above the initial 100), velocity
 *       and gun heat are within engine bounds, and the recorded
 *       running score never decreases.</li>
 *   <li>Scores recomputed from events: survival (+50 per round
 *       alive at round end) and last-survivor bonus (+10 per round
 *       won) from {@code round_ended} and the alive set;
 *       firsts/seconds from round outcomes and death turns
 *       (simultaneous deaths share a placement, as the engine
 *       scores them); bullet damage summed from
 *       {@code bullet_hit} credited damage; bullet/ram kill bonuses
 *       (20%/30% of the damage dealt to the victim that round,
 *       only when the killer is still alive) from {@code death}
 *       events; ram damage from {@code robot_hit} ram flags.</li>
 *   <li>The {@code battle_ended} results must match the
 *       recomputation, and the sandbox stdout BattleResult lines
 *       must match {@code battle_ended} field for field. The
 *       returned results are the validated recording results, not
 *       the stdout claim.</li>
 * </ul>
 *
 * <p>Precision: the engine rounds recorded numbers to 4 decimals
 * and truncates score components to ints, so recomputed doubles
 * are compared against the claimed ints with a truncation-aware
 * tolerance. One component is not exactly derivable: a killing
 * ram's credited damage is capped at the victim's remaining
 * energy, which {@code robot_hit} does not record, so ram damage
 * and the ram kill bonus are validated as ranges
 * ([0, 1.2] score per killing ram) instead of exact values.
 * The bullet kill bonus has no field of its own in the result
 * (historical format); it is folded into {@code score} and is
 * checked through the total and through
 * {@code score >= sum of claimed components}.
 *
 * <p>Residual Phase-1 limit (design doc hard gate): this checks
 * legality and internal consistency, not authenticity. While the
 * engine and both robots share one JVM, tampering code could in
 * principle fabricate a fully self-consistent legal recording of
 * a battle that never happened. Strictly trustworthy results
 * require the Phase 2 per-robot process protocol.
 */
final class RecordingValidator {

    static final long MAX_RECORDING_BYTES = SandboxBattleRunner.MAX_RECORDING_BYTES;
    static final int MAX_LINE_BYTES = 1024 * 1024;
    static final long MAX_EVENTS = 2_000_000;
    static final long MAX_VALIDATION_MILLIS = 30_000;

    private static final double EPS = 0.001;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> KNOWN_TYPES = Set.of(
            "battle_started", "round_started", "turn", "shot",
            "bullet_hit", "bullet_hit_bullet", "bullet_missed", "scan",
            "robot_hit", "wall_hit", "death", "skipped_turn",
            "round_ended", "match_killed", "robot_error", "battle_ended");
    private static final Set<String> DEATH_CAUSES = Set.of(
            "bullet", "ram", "wall", "inactivity");

    private RecordingValidator() {
    }

    /**
     * Validates {@code recordingFile} for {@code battleId} under
     * {@code config}, cross-checks {@code stdoutResults} against
     * the recording's {@code battle_ended} results, and returns
     * the validated results in participant order. Throws
     * IOException with the reason on any mismatch; the caller
     * fails the battle and sends no BattleFinished.
     */
    static List<BattleResult> validate(Path recordingFile, UUID battleId,
                                       BattleConfig config,
                                       List<BattleResult> stdoutResults)
            throws IOException {
        if (recordingFile == null || !Files.isRegularFile(recordingFile)) {
            throw new IOException("sandbox wrote no recording to validate");
        }
        long size = Files.size(recordingFile);
        if (size == 0 || size > MAX_RECORDING_BYTES) {
            throw new IOException("recording size " + size
                    + " outside (0, " + MAX_RECORDING_BYTES + "]");
        }
        State state = new State(battleId, config);
        long deadlineNanos = System.nanoTime()
                + MAX_VALIDATION_MILLIS * 1_000_000L;
        try (InputStream in = new BufferedInputStream(
                Files.newInputStream(recordingFile))) {
            String line;
            long lineNumber = 0;
            while ((line = readBoundedLine(in)) != null) {
                lineNumber++;
                if (line.isBlank()) {
                    continue;
                }
                if (lineNumber > MAX_EVENTS) {
                    throw new IOException("recording exceeds "
                            + MAX_EVENTS + " events");
                }
                if ((lineNumber & 0x3FFF) == 0
                        && System.nanoTime() > deadlineNanos) {
                    throw new IOException("recording validation exceeded "
                            + MAX_VALIDATION_MILLIS + "ms");
                }
                JsonNode event;
                try {
                    event = MAPPER.readTree(line);
                } catch (IOException e) {
                    throw new IOException("recording line " + lineNumber
                            + " is not valid JSON: " + e.getMessage());
                }
                state.accept(event, lineNumber);
            }
        }
        List<BattleResult> validated = state.finish();
        requireStdoutMatches(validated, stdoutResults);
        return validated;
    }

    /** One line, capped: a single event must not allocate unboundedly. */
    private static String readBoundedLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') {
                break;
            }
            buffer.write(b);
            if (buffer.size() > MAX_LINE_BYTES) {
                throw new IOException("recording line exceeds "
                        + MAX_LINE_BYTES + " bytes");
            }
        }
        if (!any) {
            return null;
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    private static void requireStdoutMatches(List<BattleResult> validated,
                                             List<BattleResult> stdoutResults)
            throws IOException {
        if (stdoutResults == null || stdoutResults.size() != validated.size()) {
            throw new IOException("sandbox stdout result count "
                    + (stdoutResults == null ? 0 : stdoutResults.size())
                    + " does not match validated recording ("
                    + validated.size() + ")");
        }
        for (int i = 0; i < validated.size(); i++) {
            BattleResult v = validated.get(i);
            BattleResult s = stdoutResults.get(i);
            if (!v.getBattleId().equals(s.getBattleId())
                    || !v.getRobotName().equals(s.getRobotName())
                    || v.getScore() != s.getScore()
                    || v.getSurvival() != s.getSurvival()
                    || v.getSurvivalBonus() != s.getSurvivalBonus()
                    || v.getBulletDamage() != s.getBulletDamage()
                    || v.getRamDamageTimes2() != s.getRamDamageTimes2()
                    || v.getRamBonus() != s.getRamBonus()
                    || v.getFirsts() != s.getFirsts()
                    || v.getSeconds() != s.getSeconds()) {
                throw new IOException("sandbox stdout result for "
                        + s.getRobotName() + " does not match validated "
                        + "recording result for " + v.getRobotName()
                        + " (stdout score " + s.getScore()
                        + ", recording score " + v.getScore() + ")");
            }
        }
    }

    /** Per-robot recomputed score state. */
    private static final class Score {
        double survival;
        double survivalBonus;
        double bulletDamage;
        double bulletKillBonusMin;
        double bulletKillBonusMax;
        double ramDamageMin;
        double ramDamageMax;
        double ramKillBonusMin;
        double ramKillBonusMax;
        int firsts;
        int seconds;
        long bulletHits;
        double lastTurnScore = -1;
    }

    private record PendingRam(String attacker, String victim, long turn) {
    }

    private record Death(String robot, String killer, String cause,
                         boolean killerAlive) {
    }

    private static final class State {
        private final UUID battleId;
        private final BattleConfig config;
        private final Map<String, Score> scores = new LinkedHashMap<>();
        private List<String> participants;
        private boolean battleStarted;
        private boolean battleEnded;
        private String endReason;
        private List<BattleResult> claimedResults;
        private int currentRound;
        private int roundsStarted;
        private int roundsEnded;
        private boolean inRound;
        private long lastTurn = -1;
        private long lastEventTurn = -1;
        private final Set<String> alive = new HashSet<>();
        private final Map<String, Long> deathTurns = new HashMap<>();
        private final Map<String, String> deathCauses = new HashMap<>();
        /** Damage dealt this round, attacker -> victim -> [min, max]. */
        private final Map<String, Map<String, double[]>> roundDamage =
                new HashMap<>();
        private final List<PendingRam> pendingRams = new ArrayList<>();
        private final List<Death> deaths = new ArrayList<>();

        State(UUID battleId, BattleConfig config) {
            this.battleId = battleId;
            this.config = config;
        }

        void accept(JsonNode event, long line) throws IOException {
            if (battleEnded) {
                throw fail(line, "event after battle_ended");
            }
            String type = text(event, "type");
            if (type == null || !KNOWN_TYPES.contains(type)) {
                throw fail(line, "unknown event type " + type);
            }
            String eventBattleId = text(event, "battleId");
            if (!battleId.toString().equals(eventBattleId)) {
                throw fail(line, type + " for wrong battle " + eventBattleId
                        + " (expected " + battleId + ")");
            }
            switch (type) {
                case "battle_started" -> battleStarted(event, line);
                case "round_started" -> roundStarted(event, line);
                case "turn" -> turn(event, line);
                case "round_ended" -> roundEnded(event, line);
                case "battle_ended" -> battleEnded(event, line);
                case "match_killed" -> {
                    // Recorded after the final round_ended.
                    if (!battleStarted || inRound) {
                        throw fail(line, "match_killed outside round end");
                    }
                    checkRoundAndTurn(event, line, true);
                    if (!"inconclusive".equals(text(event, "reason"))) {
                        throw fail(line, "match_killed with unknown reason "
                                + text(event, "reason"));
                    }
                }
                case "bullet_hit" -> bulletHit(event, line);
                case "robot_hit" -> robotHit(event, line);
                case "death" -> death(event, line);
                case "shot" -> {
                    requireInRound(type, line);
                    checkRoundAndTurn(event, line, false);
                    requireParticipant(text(event, "robot"), line, type);
                    checkPower(event, "power", line);
                    checkPosition(event, line);
                }
                case "bullet_hit_bullet" -> {
                    requireInRound(type, line);
                    checkRoundAndTurn(event, line, false);
                    requireParticipant(text(event, "robotA"), line, type);
                    requireParticipant(text(event, "robotB"), line, type);
                    checkPower(event, "powerA", line);
                    checkPower(event, "powerB", line);
                    checkPosition(event, line);
                }
                case "bullet_missed" -> {
                    requireInRound(type, line);
                    checkRoundAndTurn(event, line, false);
                    requireParticipant(text(event, "shooter"), line, type);
                }
                case "scan" -> {
                    requireInRound(type, line);
                    checkRoundAndTurn(event, line, false);
                    requireParticipant(text(event, "scanner"), line, type);
                    requireParticipant(text(event, "target"), line, type);
                    double distance = number(event, "distance", line);
                    double diagonal = Math.hypot(config.battlefieldWidth(),
                            config.battlefieldHeight());
                    if (distance < -EPS || distance > diagonal + EPS) {
                        throw fail(line, "scan distance " + distance
                                + " outside arena diagonal");
                    }
                }
                case "wall_hit" -> {
                    requireInRound(type, line);
                    checkRoundAndTurn(event, line, false);
                    requireParticipant(text(event, "robot"), line, type);
                    if (number(event, "damage", line) < -EPS) {
                        throw fail(line, "wall_hit with negative damage");
                    }
                }
                case "skipped_turn" -> {
                    requireInRound(type, line);
                    checkRoundAndTurn(event, line, false);
                    requireParticipant(text(event, "robot"), line, type);
                }
                case "robot_error" -> {
                    // A robot thread can also throw in a round/battle
                    // end handler, after round_ended.
                    if (!battleStarted) {
                        throw fail(line, "robot_error before battle_started");
                    }
                    int round = intField(event, "round", line);
                    if (round < 1 || round > Math.max(1, roundsStarted)) {
                        throw fail(line, "robot_error for round " + round);
                    }
                    requireParticipant(text(event, "robot"), line, type);
                }
                default -> throw fail(line, "unhandled event type " + type);
            }
        }

        List<BattleResult> finish() throws IOException {
            if (!battleStarted) {
                throw new IOException("recording has no battle_started event");
            }
            if (!battleEnded) {
                throw new IOException("recording has no battle_ended event");
            }
            if (inRound) {
                throw new IOException("recording ends inside round "
                        + currentRound + " without round_ended");
            }
            if ("completed".equals(endReason)
                    && roundsStarted != config.rounds()) {
                throw new IOException("completed battle played "
                        + roundsStarted + " rounds, expected "
                        + config.rounds());
            }
            if ("inconclusive".equals(endReason)
                    && roundsStarted >= config.rounds()) {
                throw new IOException("inconclusive battle played all "
                        + roundsStarted + " rounds");
            }
            for (BattleResult claimed : claimedResults) {
                checkClaimed(claimed);
            }
            return claimedResults;
        }

        private void battleStarted(JsonNode event, long line) throws IOException {
            if (battleStarted) {
                throw fail(line, "second battle_started");
            }
            JsonNode recorded = event.path("config");
            if (!recorded.isObject()) {
                throw fail(line, "battle_started without config");
            }
            checkConfigInt(recorded, "rounds", config.rounds(), line);
            checkConfigInt(recorded, "battlefieldWidth",
                    config.battlefieldWidth(), line);
            checkConfigInt(recorded, "battlefieldHeight",
                    config.battlefieldHeight(), line);
            checkConfigDouble(recorded, "initialEnergy",
                    config.initialEnergy(), line);
            checkConfigDouble(recorded, "robotSize", config.robotSize(), line);
            JsonNode names = event.path("participants");
            if (!names.isArray() || names.size() != 2) {
                throw fail(line, "battle_started must list exactly 2 participants");
            }
            participants = new ArrayList<>();
            for (JsonNode name : names) {
                String participant = name.asText(null);
                if (participant == null || participant.isBlank()
                        || participants.contains(participant)) {
                    throw fail(line, "bad participant " + participant);
                }
                participants.add(participant);
                scores.put(participant, new Score());
            }
            battleStarted = true;
        }

        private void roundStarted(JsonNode event, long line) throws IOException {
            if (!battleStarted) {
                throw fail(line, "round_started before battle_started");
            }
            if (inRound) {
                throw fail(line, "round_started inside round " + currentRound
                        + " without round_ended");
            }
            int round = intField(event, "round", line);
            if (round != roundsStarted + 1 || round > config.rounds()) {
                throw fail(line, "round_started " + round + ", expected "
                        + (roundsStarted + 1) + " of " + config.rounds());
            }
            currentRound = round;
            roundsStarted = round;
            inRound = true;
            lastTurn = -1;
            lastEventTurn = -1;
            alive.clear();
            alive.addAll(participants);
            deathTurns.clear();
            deathCauses.clear();
            roundDamage.clear();
            pendingRams.clear();
            deaths.clear();
        }

        private void turn(JsonNode event, long line) throws IOException {
            requireInRound("turn", line);
            int round = intField(event, "round", line);
            long turn = longField(event, "turn", line);
            if (round != currentRound) {
                throw fail(line, "turn for round " + round
                        + " while in round " + currentRound);
            }
            if (turn <= lastTurn) {
                throw fail(line, "turn numbers must strictly increase "
                        + "within a round (saw " + turn + " after "
                        + lastTurn + ")");
            }
            lastTurn = turn;
            lastEventTurn = Math.max(lastEventTurn, turn);
            JsonNode robots = event.path("robots");
            if (!robots.isArray() || robots.size() != participants.size()) {
                throw fail(line, "turn snapshot must list every participant");
            }
            Set<String> seen = new HashSet<>();
            for (JsonNode robot : robots) {
                String name = text(robot, "name");
                requireParticipant(name, line, "turn");
                if (!seen.add(name)) {
                    throw fail(line, "turn snapshot lists " + name + " twice");
                }
                checkPosition(robot, line);
                Score score = scores.get(name);
                double energy = number(robot, "energy", line);
                // No fixed energy cap: bullet-hit bonuses (max
                // 3 * power 3 = 9 per hit) can push energy above
                // the initial value, but never above initial plus
                // the bonuses actually earned so far.
                double maxEnergy = config.initialEnergy()
                        + 9.0 * score.bulletHits;
                if (energy < -EPS || energy > maxEnergy + EPS) {
                    throw fail(line, name + " energy " + energy
                            + " outside [0, " + maxEnergy + "]");
                }
                double velocity = number(robot, "velocity", line);
                if (Math.abs(velocity) > 8.0 + EPS) {
                    throw fail(line, name + " velocity " + velocity
                            + " exceeds max 8");
                }
                double gunHeat = number(robot, "gunHeat", line);
                if (gunHeat < -EPS
                        || gunHeat > config.initialGunHeat() + EPS) {
                    throw fail(line, name + " gunHeat " + gunHeat
                            + " outside [0, " + config.initialGunHeat() + "]");
                }
                double recordedScore = number(robot, "score", line);
                if (recordedScore < score.lastTurnScore - EPS) {
                    throw fail(line, name + " recorded score decreased from "
                            + score.lastTurnScore + " to " + recordedScore);
                }
                score.lastTurnScore = recordedScore;
                boolean robotAlive = robot.path("alive").asBoolean(false);
                if (robotAlive != alive.contains(name)) {
                    throw fail(line, name + " alive=" + robotAlive
                            + " contradicts death events");
                }
            }
            JsonNode bullets = event.path("bullets");
            if (bullets.isArray()) {
                for (JsonNode bullet : bullets) {
                    requireParticipant(text(bullet, "owner"), line, "bullet");
                    checkPosition(bullet, line);
                    checkPower(bullet, "power", line);
                }
            }
        }

        private void bulletHit(JsonNode event, long line) throws IOException {
            requireInRound("bullet_hit", line);
            checkRoundAndTurn(event, line, false);
            String shooter = text(event, "shooter");
            String victim = text(event, "victim");
            requireParticipant(shooter, line, "bullet_hit");
            requireParticipant(victim, line, "bullet_hit");
            if (shooter.equals(victim)) {
                throw fail(line, "bullet_hit shooter equals victim");
            }
            double power = checkPower(event, "power", line);
            double damage = number(event, "damage", line);
            double maxDamage = 4 * power + (power > 1 ? 2 * (power - 1) : 0);
            if (damage < -EPS || damage > maxDamage + EPS) {
                throw fail(line, "bullet_hit damage " + damage
                        + " exceeds max " + maxDamage + " for power " + power);
            }
            if (number(event, "victimEnergy", line) < -EPS) {
                throw fail(line, "bullet_hit with negative victimEnergy");
            }
            Score score = scores.get(shooter);
            score.bulletDamage += damage;
            score.bulletHits++;
            addRoundDamage(shooter, victim, damage, damage);
        }

        private void robotHit(JsonNode event, long line) throws IOException {
            requireInRound("robot_hit", line);
            long turn = checkRoundAndTurn(event, line, false);
            String a = text(event, "robotA");
            String b = text(event, "robotB");
            requireParticipant(a, line, "robot_hit");
            requireParticipant(b, line, "robot_hit");
            if (a.equals(b)) {
                throw fail(line, "robot_hit with same robot twice");
            }
            if (event.path("aRams").asBoolean(false)) {
                pendingRams.add(new PendingRam(a, b, turn));
                addRoundDamage(a, b, 0, 0.6);
            }
            if (event.path("bRams").asBoolean(false)) {
                pendingRams.add(new PendingRam(b, a, turn));
                addRoundDamage(b, a, 0, 0.6);
            }
        }

        private void death(JsonNode event, long line) throws IOException {
            requireInRound("death", line);
            long turn = checkRoundAndTurn(event, line, false);
            String robot = text(event, "robot");
            requireParticipant(robot, line, "death");
            if (!alive.remove(robot)) {
                throw fail(line, robot + " dies twice in round "
                        + currentRound);
            }
            String cause = text(event, "cause");
            if (cause == null || !DEATH_CAUSES.contains(cause)) {
                throw fail(line, "death with unknown cause " + cause);
            }
            deathTurns.put(robot, turn);
            deathCauses.put(robot, cause);
            JsonNode killerNode = event.path("killer");
            String killer = killerNode.isNull() ? null : killerNode.asText(null);
            if (killer != null) {
                requireParticipant(killer, line, "death");
                if (killer.equals(robot)) {
                    throw fail(line, robot + " killed by itself");
                }
            }
            // Kill bonuses are computed at round end, not here:
            // the engine records the death before the killing
            // bullet_hit/robot_hit event, so the round damage map
            // is incomplete at this point. Whether the killer was
            // alive at the death (engine killRobot pays no bonus
            // to a dead killer, e.g. a bullet in flight from a
            // dead shooter) is captured now.
            deaths.add(new Death(robot, killer, cause,
                    killer != null && alive.contains(killer)));
        }

        private void roundEnded(JsonNode event, long line) throws IOException {
            requireInRound("round_ended", line);
            int round = intField(event, "round", line);
            if (round != currentRound) {
                throw fail(line, "round_ended for round " + round
                        + " while in round " + currentRound);
            }
            long turns = longField(event, "turns", line);
            if (turns != lastTurn + 1) {
                throw fail(line, "round_ended turns " + turns
                        + " does not match last turn " + lastTurn);
            }
            JsonNode winnerNode = event.path("winner");
            String winner = winnerNode.isNull() ? null : winnerNode.asText(null);
            if (winner != null) {
                requireParticipant(winner, line, "round_ended");
                if (alive.size() != 1 || !alive.contains(winner)) {
                    throw fail(line, "round winner " + winner
                            + " is not the sole survivor " + alive);
                }
            } else if (alive.size() == 1) {
                throw fail(line, "round has sole survivor " + alive
                        + " but no winner");
            }
            resolvePendingRams();
            scoreKillBonuses();
            for (String name : alive) {
                scores.get(name).survival += 50;
            }
            if (winner != null) {
                scores.get(winner).survivalBonus += 10.0 * (participants.size() - 1);
            }
            scorePlacements();
            roundsEnded++;
            inRound = false;
        }

        /**
         * A ram's credited score is 1.2, except a killing ram,
         * where it is 2x the victim's remaining energy (unknown,
         * in (0, 1.2]) because robot_hit does not record it.
         */
        private void resolvePendingRams() {
            for (PendingRam ram : pendingRams) {
                Score score = scores.get(ram.attacker());
                boolean killing = "ram".equals(deathCauses.get(ram.victim()))
                        && deathTurns.getOrDefault(ram.victim(), -1L) == ram.turn();
                if (killing) {
                    score.ramDamageMax += 1.2;
                } else {
                    score.ramDamageMin += 1.2;
                    score.ramDamageMax += 1.2;
                }
            }
            pendingRams.clear();
        }

        private void scoreKillBonuses() {
            for (Death death : deaths) {
                if (death.killer() == null || !death.killerAlive()) {
                    continue;
                }
                double[] dealt = roundDamage
                        .getOrDefault(death.killer(), Map.of())
                        .getOrDefault(death.robot(), new double[]{0, 0});
                Score score = scores.get(death.killer());
                if ("bullet".equals(death.cause())) {
                    score.bulletKillBonusMin += 0.2 * dealt[0];
                    score.bulletKillBonusMax += 0.2 * dealt[1];
                } else if ("ram".equals(death.cause())) {
                    score.ramKillBonusMin += 0.3 * dealt[0];
                    score.ramKillBonusMax += 0.3 * dealt[1];
                }
            }
        }

        private void scorePlacements() {
            int rank = 1;
            if (!alive.isEmpty()) {
                for (String name : alive) {
                    scores.get(name).firsts++;
                }
                rank = 2;
            }
            List<Map.Entry<String, Long>> dead =
                    new ArrayList<>(deathTurns.entrySet());
            dead.sort((x, y) -> Long.compare(y.getValue(), x.getValue()));
            int i = 0;
            while (i < dead.size() && rank <= 3) {
                long deathTurn = dead.get(i).getValue();
                while (i < dead.size() && dead.get(i).getValue() == deathTurn) {
                    Score score = scores.get(dead.get(i).getKey());
                    if (rank == 1) {
                        score.firsts++;
                    } else if (rank == 2) {
                        score.seconds++;
                    }
                    i++;
                }
                rank++;
            }
        }

        private void battleEnded(JsonNode event, long line) throws IOException {
            if (!battleStarted) {
                throw fail(line, "battle_ended before battle_started");
            }
            if (inRound) {
                throw fail(line, "battle_ended inside round " + currentRound);
            }
            endReason = text(event, "endReason");
            if (!"completed".equals(endReason)
                    && !"inconclusive".equals(endReason)) {
                throw fail(line, "battle_ended with unknown endReason "
                        + endReason);
            }
            JsonNode results = event.path("results");
            if (!results.isArray() || results.size() != participants.size()) {
                throw fail(line, "battle_ended must carry one result "
                        + "per participant");
            }
            claimedResults = new ArrayList<>();
            for (int i = 0; i < results.size(); i++) {
                JsonNode result = results.get(i);
                String name = text(result, "robotName");
                if (!participants.get(i).equals(name)) {
                    throw fail(line, "battle_ended result " + i + " is "
                            + name + ", expected participant "
                            + participants.get(i));
                }
                if (!battleId.toString().equals(text(result, "battleId"))) {
                    throw fail(line, "battle_ended result for " + name
                            + " carries wrong battleId");
                }
                claimedResults.add(new BattleResult(
                        battleId.toString(), name,
                        intField(result, "score", line),
                        intField(result, "survival", line),
                        intField(result, "survivalBonus", line),
                        intField(result, "bulletDamage", line),
                        intField(result, "ramDamageTimes2", line),
                        intField(result, "ramBonus", line),
                        intField(result, "firsts", line),
                        intField(result, "seconds", line)));
            }
            battleEnded = true;
        }

        private void checkClaimed(BattleResult claimed) throws IOException {
            Score score = scores.get(claimed.getRobotName());
            String name = claimed.getRobotName();
            if (claimed.getSurvival() != (int) score.survival) {
                throw mismatch(name, "survival", claimed.getSurvival(),
                        score.survival);
            }
            if (claimed.getSurvivalBonus() != (int) score.survivalBonus) {
                throw mismatch(name, "survivalBonus",
                        claimed.getSurvivalBonus(), score.survivalBonus);
            }
            if (claimed.getFirsts() != score.firsts) {
                throw mismatch(name, "firsts", claimed.getFirsts(), score.firsts);
            }
            if (claimed.getSeconds() != score.seconds) {
                throw mismatch(name, "seconds", claimed.getSeconds(),
                        score.seconds);
            }
            // Recorded numbers are rounded to 4 decimals; allow
            // that accumulation plus int truncation.
            double rounding = 0.001 + 0.00005 * score.bulletHits;
            checkTruncated(name, "bulletDamage", claimed.getBulletDamage(),
                    score.bulletDamage, score.bulletDamage, rounding);
            checkTruncated(name, "ramDamageTimes2",
                    claimed.getRamDamageTimes2(),
                    score.ramDamageMin, score.ramDamageMax, EPS);
            checkTruncated(name, "ramBonus", claimed.getRamBonus(),
                    score.ramKillBonusMin, score.ramKillBonusMax, EPS);
            double totalMin = score.survival + score.survivalBonus
                    + score.bulletDamage + score.bulletKillBonusMin
                    + score.ramDamageMin + score.ramKillBonusMin;
            double totalMax = score.survival + score.survivalBonus
                    + score.bulletDamage + score.bulletKillBonusMax
                    + score.ramDamageMax + score.ramKillBonusMax;
            checkTruncated(name, "score", claimed.getScore(),
                    totalMin, totalMax, rounding);
            int componentSum = claimed.getSurvival()
                    + claimed.getSurvivalBonus() + claimed.getBulletDamage()
                    + claimed.getRamDamageTimes2() + claimed.getRamBonus();
            if (claimed.getScore() < componentSum) {
                throw new IOException("recording result for " + name
                        + ": score " + claimed.getScore()
                        + " is below the sum of its components "
                        + componentSum);
            }
            if (claimed.getScore() < 0 || claimed.getBulletDamage() < 0
                    || claimed.getRamDamageTimes2() < 0
                    || claimed.getRamBonus() < 0) {
                throw new IOException("recording result for " + name
                        + " has a negative component");
            }
        }

        private void checkTruncated(String name, String field, int claimed,
                                    double min, double max, double tolerance)
                throws IOException {
            // Claimed is the int truncation of a true value in
            // [min, max] (up to recording rounding).
            if (claimed > max + tolerance || claimed <= min - 1 - tolerance) {
                throw new IOException("recording result for " + name + ": "
                        + field + " claimed " + claimed
                        + " but recomputed from events as "
                        + (min == max ? Double.toString(min)
                                : "[" + min + ", " + max + "]"));
            }
        }

        private IOException mismatch(String name, String field,
                                     int claimed, double recomputed) {
            return new IOException("recording result for " + name + ": "
                    + field + " claimed " + claimed
                    + " but recomputed from events as " + recomputed);
        }

        private void addRoundDamage(String attacker, String victim,
                                    double min, double max) {
            double[] dealt = roundDamage
                    .computeIfAbsent(attacker, k -> new HashMap<>())
                    .computeIfAbsent(victim, k -> new double[]{0, 0});
            dealt[0] += min;
            dealt[1] += max;
        }

        private void requireInRound(String type, long line) throws IOException {
            if (!battleStarted) {
                throw fail(line, type + " before battle_started");
            }
            if (!inRound) {
                throw fail(line, type + " outside a round");
            }
        }

        /**
         * Events inside a turn carry that turn's number and appear
         * before its turn snapshot, so their turn is the last
         * snapshot turn or the next one; never decreasing.
         */
        private long checkRoundAndTurn(JsonNode event, long line,
                                       boolean allowLastTurn)
                throws IOException {
            int round = intField(event, "round", line);
            if (round != currentRound) {
                throw fail(line, "event for round " + round
                        + " while in round " + currentRound);
            }
            long turn = longField(event, "turn", line);
            long floor = allowLastTurn ? lastTurn : lastEventTurn;
            if (turn < floor || turn > lastTurn + 1) {
                throw fail(line, "event turn " + turn
                        + " out of sequence (last turn snapshot "
                        + lastTurn + ")");
            }
            lastEventTurn = Math.max(lastEventTurn, turn);
            return turn;
        }

        private void requireParticipant(String name, long line, String type)
                throws IOException {
            if (name == null || participants == null
                    || !participants.contains(name)) {
                throw fail(line, type + " names non-participant " + name);
            }
        }

        private void checkPosition(JsonNode node, long line) throws IOException {
            double x = number(node, "x", line);
            double y = number(node, "y", line);
            if (x < -EPS || x > config.battlefieldWidth() + EPS
                    || y < -EPS || y > config.battlefieldHeight() + EPS) {
                throw fail(line, "position (" + x + ", " + y
                        + ") outside arena " + config.battlefieldWidth()
                        + "x" + config.battlefieldHeight());
            }
        }

        private double checkPower(JsonNode node, String field, long line)
                throws IOException {
            double power = number(node, field, line);
            // Lower bound is 0, not the 0.1 minimum bullet power:
            // the engine caps a shot at the shooter's remaining
            // energy, so a nearly-dead robot fires power < 0.1
            // (recorded as 0.0 after rounding). CI smoke caught a
            // legit battle rejected for exactly this.
            if (power < -EPS || power > 3.0 + EPS) {
                throw fail(line, field + " " + power + " outside [0, 3]");
            }
            return power;
        }

        private void checkConfigInt(JsonNode recorded, String field,
                                    int expected, long line)
                throws IOException {
            if (recorded.path(field).asInt(Integer.MIN_VALUE) != expected) {
                throw fail(line, "recorded config " + field + "="
                        + recorded.path(field).asText()
                        + ", expected " + expected);
            }
        }

        private void checkConfigDouble(JsonNode recorded, String field,
                                       double expected, long line)
                throws IOException {
            JsonNode value = recorded.path(field);
            if (!value.isNumber()
                    || Math.abs(value.asDouble() - expected) > EPS) {
                throw fail(line, "recorded config " + field + "="
                        + value.asText() + ", expected " + expected);
            }
        }

        private IOException fail(long line, String reason) {
            return new IOException("invalid recording line " + line
                    + ": " + reason);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    private static double number(JsonNode node, String field, long line)
            throws IOException {
        JsonNode value = node.path(field);
        if (!value.isNumber() || !Double.isFinite(value.asDouble())) {
            throw new IOException("invalid recording line " + line
                    + ": field " + field + " is not a finite number");
        }
        return value.asDouble();
    }

    private static int intField(JsonNode node, String field, long line)
            throws IOException {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber()) {
            throw new IOException("invalid recording line " + line
                    + ": field " + field + " is not an integer");
        }
        return value.asInt();
    }

    private static long longField(JsonNode node, String field, long line)
            throws IOException {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber()) {
            throw new IOException("invalid recording line " + line
                    + ": field " + field + " is not an integer");
        }
        return value.asLong();
    }
}
