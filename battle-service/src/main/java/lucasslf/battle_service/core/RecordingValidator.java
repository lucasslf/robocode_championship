package lucasslf.battle_service.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lucasslf.battle_engine.BattleConfig;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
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
 *   <li>Binding: {@code battle_started} participants and
 *       {@code battle_ended} results must equal the expected
 *       participants (derived supervisor-side from the
 *       hash-verified jars' {@code robot.classname} before any
 *       robot code runs) in order; the recorded config must match
 *       the config the supervisor asked for in full (rounds, arena,
 *       maxTurnsPerRound, gunCoolingRate, inactivityTime,
 *       maxConsecutiveDraws, initialEnergy, robotSize,
 *       initialGunHeat). The seed is not checked: it is no longer
 *       recorded. Integer fields that overflow int/long are
 *       rejected, never truncated.</li>
 *   <li>Structure: exactly one {@code battle_started} (first) and
 *       one {@code battle_ended} (last); every event carries the
 *       expected battleId; rounds run 1..N in sequence, each closed
 *       by {@code round_ended} only when at most one robot is alive
 *       or the turn cap is reached; a completed battle plays every
 *       round and contains no {@code match_killed}; an inconclusive
 *       one requires a {@code match_killed} after a draw streak of
 *       at least maxConsecutiveDraws with rounds remaining.</li>
 *   <li>Continuity: turn numbers are consecutive from 0 and events
 *       arrive in engine phase order (skipped, shot, bullets,
 *       walls, robot collision, scans, inactivity deaths, turn
 *       snapshot). An exact per-robot energy/gun-heat model
 *       (carried without resync, so tolerance cannot drift into
 *       free energy/cooling; issue #156) accounts for shot costs, bullet
 *       damage and hit bonuses, ram and wall damage, and the 0.1
 *       inactivity drain (the only unexplained drop allowed, and
 *       only after inactivityTime). Shots require a live robot with
 *       a cool gun, power within energy, at most one per turn, from
 *       the previous snapshot position. Bullet hits/misses/
 *       bullet-bullet collisions consume a prior unmatched shot
 *       from the same round (misses are counted, not power-matched;
 *       the snapshot bullet list must reconcile with the unmatched
 *       shots minus misses). Credited bullet damage is
 *       min(full damage, victim energy) and victimEnergy is exact.
 *       Rams require both robots alive and within robotSize+16 in
 *       the previous snapshot and cost both 0.6; wall damage is in
 *       [0, 3], bounded by pre-hit velocity, and the snapshot sits
 *       on the wall margin. Bullet hits/misses/bullet-bullet
 *       collisions and snapshot bullets must match the tracked
 *       shot's trajectory (origin, heading, speed, travel time);
 *       scans must lie in the radar sweep arc; the shared
 *       inactivity counter/accumulator is modelled exactly, so
 *       the drain cannot be fabricated mid-firefight; spawn
 *       positions respect the spawn margin and live robots do
 *       not overlap without a ram. Deaths happen once, with cause/killer consistent
 *       and explained by fatal damage: bullet/ram deaths precede
 *       their cause event in the recording and stay pending until
 *       that event resolves them by the snapshot; inactivity death
 *       requires turn &gt; inactivityTime and energy &le; 0.1.
 *       Snapshot position moves at most 8 per turn (plus
 *       robotSize/2 separation on a robot_hit turn), heading/gun/
 *       radar deltas and velocity delta are within engine bounds,
 *       and snapshot energy, gun heat and running score equal the
 *       model. Tolerances are ~0.01, covering the recording's
 *       4-decimal rounding.</li>
 *   <li>Scores recomputed from events: survival (+50 per round
 *       alive at round end) and last-survivor bonus (+10 per round
 *       won) from {@code round_ended} and the alive set;
 *       firsts/seconds from round outcomes and death turns
 *       (simultaneous deaths share a placement, as the engine
 *       scores them); bullet damage summed from
 *       {@code bullet_hit} credited damage; bullet/ram kill bonuses
 *       (20%/30% of the damage dealt to the victim that round,
 *       only when the killer is still alive) from {@code death}
 *       events; ram damage from {@code robot_hit} ram flags and
 *       the victim's modelled energy. The {@code battle_ended}
 *       results must match the recomputation, and the sandbox
 *       stdout BattleResult lines must match {@code battle_ended}
 *       field for field. The returned results are the validated
 *       recording results, not the stdout claim.</li>
 * </ul>
 *
 * <p>Precision: the engine rounds recorded numbers to 4 decimals
 * and truncates score components to ints, so recomputed doubles
 * are compared against the claimed ints with a truncation-aware
 * tolerance. The bullet kill bonus has no field of its own in the
 * result (historical format); it is folded into {@code score} and
 * is checked through the total and through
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

    /** Tolerance for recorded doubles (4-decimal rounding). */
    private static final double TOL = 0.01;
    private static final double EPS = 0.001;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> KNOWN_TYPES = Set.of(
            "battle_started", "round_started", "turn", "shot",
            "bullet_hit", "bullet_hit_bullet", "bullet_missed", "scan",
            "robot_hit", "wall_hit", "death", "skipped_turn",
            "round_ended", "match_killed", "robot_error", "battle_ended",
            // Schema v2 capture events (docs/recording-schema.md).
            "console", "paint", "debug_properties");
    /** Exact field sets per event type (issue #156): unknown
     * fields are rejected instead of ignored, so a fabricated
     * recording cannot smuggle unvalidated payload past the
     * validator. Nested objects are checked where they appear. */
    private static final Map<String, Set<String>> KNOWN_FIELDS = Map.ofEntries(
            Map.entry("battle_started", Set.of("type", "battleId",
                    "schemaVersion", "config", "participants",
                    "participantDetails")),
            Map.entry("round_started", Set.of("type", "battleId", "round")),
            Map.entry("turn", Set.of("type", "battleId", "round", "turn",
                    "robots", "bullets", "explosions")),
            Map.entry("shot", Set.of("type", "battleId", "round", "turn",
                    "robot", "power", "x", "y", "heading")),
            Map.entry("bullet_hit", Set.of("type", "battleId", "round",
                    "turn", "shooter", "victim", "power", "damage",
                    "victimEnergy")),
            Map.entry("bullet_hit_bullet", Set.of("type", "battleId",
                    "round", "turn", "robotA", "robotB", "powerA",
                    "powerB", "x", "y")),
            Map.entry("bullet_missed", Set.of("type", "battleId", "round",
                    "turn", "shooter")),
            Map.entry("scan", Set.of("type", "battleId", "round", "turn",
                    "scanner", "target", "distance")),
            Map.entry("robot_hit", Set.of("type", "battleId", "round",
                    "turn", "robotA", "robotB", "aRams", "bRams")),
            Map.entry("wall_hit", Set.of("type", "battleId", "round",
                    "turn", "robot", "damage")),
            Map.entry("death", Set.of("type", "battleId", "round", "turn",
                    "robot", "killer", "cause")),
            Map.entry("skipped_turn", Set.of("type", "battleId", "round",
                    "turn", "robot")),
            Map.entry("round_ended", Set.of("type", "battleId", "round",
                    "turns", "winner")),
            Map.entry("match_killed", Set.of("type", "battleId", "round",
                    "turn", "reason")),
            Map.entry("robot_error", Set.of("type", "battleId", "round",
                    "turn", "robot", "error", "stackTrace")),
            Map.entry("battle_ended", Set.of("type", "battleId",
                    "endReason", "results")),
            Map.entry("console", Set.of("type", "battleId", "round",
                    "turn", "robot", "text")),
            Map.entry("paint", Set.of("type", "battleId", "round", "turn",
                    "robot", "ops", "truncated")),
            Map.entry("debug_properties", Set.of("type", "battleId",
                    "round", "turn", "robot", "properties",
                    "truncated")));
    private static final Set<String> PAINT_OPS = Set.of(
            "line", "rect", "oval", "arc", "polygon", "polyline", "text");
    private static final int MAX_SCHEMA_VERSION = 2;
    private static final Set<String> DEATH_CAUSES = Set.of(
            "bullet", "ram", "wall", "inactivity");

    // Engine phase order within a turn (BattleEngine.applyTurnLocked,
    // with skipped_turn recorded by the turn gate before the turn).
    private static final int PHASE_SKIPPED = 0;
    private static final int PHASE_SHOT = 1;
    private static final int PHASE_BULLET = 2;
    private static final int PHASE_WALL = 3;
    private static final int PHASE_RAM = 4;
    private static final int PHASE_SCAN = 5;
    private static final int PHASE_INACTIVITY = 6;
    private static final int PHASE_TURN = 7;

    private RecordingValidator() {
    }

    /**
     * Validates {@code recordingFile} for {@code battleId} under
     * {@code config} against {@code expectedParticipants} (the two
     * robot classnames the supervisor derived from the
     * hash-verified jars before the sandbox ran, in battle order),
     * cross-checks {@code stdoutResults} against the recording's
     * {@code battle_ended} results, and returns the validated
     * results in participant order. Throws IOException with the
     * reason on any mismatch; the caller fails the battle and
     * sends no BattleFinished.
     */
    static List<BattleResult> validate(Path recordingFile, UUID battleId,
                                       BattleConfig config,
                                       List<String> expectedParticipants,
                                       List<BattleResult> stdoutResults)
            throws IOException {
        if (expectedParticipants == null
                || expectedParticipants.size() != 2
                || expectedParticipants.stream().anyMatch(
                        name -> name == null || name.isBlank())
                || expectedParticipants.get(0)
                        .equals(expectedParticipants.get(1))) {
            throw new IOException("expected participants must be two "
                    + "distinct robot names, got " + expectedParticipants);
        }
        // NOFOLLOW (issue #156): the recording lives in the
        // sandbox-writable temp dir; a waived robot could replace
        // it with a symlink and the root supervisor must not read
        // (or later store/quarantine) the target.
        if (recordingFile == null || !Files.isRegularFile(
                recordingFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("sandbox wrote no recording to validate");
        }
        long size = Files.readAttributes(recordingFile,
                BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS).size();
        if (size == 0 || size > MAX_RECORDING_BYTES) {
            throw new IOException("recording size " + size
                    + " outside (0, " + MAX_RECORDING_BYTES + "]");
        }
        State state = new State(battleId, config, expectedParticipants);
        long deadlineNanos = System.nanoTime()
                + MAX_VALIDATION_MILLIS * 1_000_000L;
        try (InputStream in = Channels.newInputStream(FileChannel.open(
                recordingFile, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS))) {
            BoundedLineReader reader = new BoundedLineReader(in);
            long lineNumber = 0;
            int lineLength;
            while ((lineLength = reader.readLine()) >= 0) {
                lineNumber++;
                if (reader.isBlank(lineLength)) {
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
                    // Parse the raw bytes: no String decode/re-encode
                    // round trip per event.
                    event = MAPPER.readTree(reader.lineBytes(), 0,
                            lineLength);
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

    /**
     * Chunked bounded line reader (#104): scans 64 KB chunks for
     * {@code '\n'} instead of reading byte-at-a-time, reusing one
     * line buffer across events. A single event must not allocate
     * unboundedly: lines over {@link #MAX_LINE_BYTES} are rejected
     * as soon as the cap is crossed, without reading the rest.
     */
    static final class BoundedLineReader {
        private static final int CHUNK_BYTES = 64 * 1024;

        private final InputStream in;
        private final byte[] chunk = new byte[CHUNK_BYTES];
        private int chunkPos;
        private int chunkLength;
        private byte[] line = new byte[8192];

        BoundedLineReader(InputStream in) {
            this.in = in;
        }

        byte[] lineBytes() {
            return line;
        }

        boolean isBlank(int length) {
            for (int i = 0; i < length; i++) {
                byte b = line[i];
                if (b != ' ' && b != '\t' && b != '\r') {
                    return false;
                }
            }
            return true;
        }

        /**
         * Reads one line (without the {@code '\n'}) into
         * {@link #lineBytes()} and returns its length, or -1 at
         * end of stream with no bytes pending. A final line with
         * no trailing newline is returned normally.
         */
        int readLine() throws IOException {
            int length = 0;
            boolean any = false;
            while (true) {
                if (chunkPos >= chunkLength) {
                    chunkLength = in.read(chunk);
                    chunkPos = 0;
                    if (chunkLength < 0) {
                        return any ? length : -1;
                    }
                }
                int start = chunkPos;
                while (chunkPos < chunkLength
                        && chunk[chunkPos] != '\n') {
                    chunkPos++;
                }
                int count = chunkPos - start;
                if (count > 0) {
                    any = true;
                    if (length + count > MAX_LINE_BYTES) {
                        throw new IOException("recording line exceeds "
                                + MAX_LINE_BYTES + " bytes");
                    }
                    ensureCapacity(length + count);
                    System.arraycopy(chunk, start, line, length, count);
                    length += count;
                }
                if (chunkPos < chunkLength) {
                    chunkPos++; // consume '\n'
                    return length;
                }
            }
        }

        private void ensureCapacity(int needed) {
            if (needed <= line.length) {
                return;
            }
            int capacity = line.length;
            while (capacity < needed) {
                capacity = Math.min(capacity * 2, MAX_LINE_BYTES);
            }
            byte[] grown = new byte[capacity];
            System.arraycopy(line, 0, grown, 0, line.length);
            line = grown;
        }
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
        double bulletKillBonus;
        double ramDamage;
        double ramKillBonus;
        int firsts;
        int seconds;
        long bulletHits;
        /** Accumulated model-vs-recorded score tolerance. */
        double tolerance = 0.02;

        double total() {
            return survival + survivalBonus + bulletDamage
                    + bulletKillBonus + ramDamage + ramKillBonus;
        }
    }

    /** A death recorded before its cause event (bullet/ram). */
    private record Death(String robot, String killer, String cause,
                         boolean killerAlive) {
    }

    private record ScanCheck(String scanner, String target, double distance) {
    }

    /** A shot in flight, tracked for trajectory checks (#156). */
    private record ShotState(double power, long turn, double x,
                             double y, double headingDeg) {
        double speed() {
            return 20 - 3 * power;
        }

        /** Bullet position after {@code steps} moves. */
        double[] positionAfter(long steps) {
            double rad = Math.toRadians(headingDeg);
            return new double[] {
                    x + Math.sin(rad) * speed() * steps,
                    y + Math.cos(rad) * speed() * steps};
        }
    }

    /**
     * Per-robot continuity model. Energy and gun heat are modelled
     * exactly from the turn's events and resynced to each snapshot;
     * position/headings/velocity are the previous snapshot's.
     */
    private static final class Model {
        boolean hasPrev;
        double prevX;
        double prevY;
        double prevHeading;
        double prevGunHeading;
        double prevRadarHeading;
        double prevVelocity;
        /** Modelled energy, evolving through the current turn. */
        double energy;
        /** Gun heat at the start of the current turn. */
        double heatStart;
        /** Modelled gun heat after this turn (next heatStart). */
        double nextHeat;
        /** Energy before this turn's inactivity drain, if applied. */
        double preDrainEnergy;
        boolean aliveAtTurnStart = true;
        String diedCauseThisTurn;
        boolean shotThisTurn;
        double shotPower;
        boolean wallThisTurn;
        double wallDamage;
        double energyBeforeWall;
        boolean ramThisTurn;
        boolean skippedThisTurn;
        boolean scannedThisTurn;

        void resetTurnFlags() {
            diedCauseThisTurn = null;
            shotThisTurn = false;
            wallThisTurn = false;
            ramThisTurn = false;
            skippedThisTurn = false;
            scannedThisTurn = false;
        }
    }

    private static final class State {
        private final UUID battleId;
        private final BattleConfig config;
        private final List<String> expectedParticipants;
        private final Map<String, Score> scores = new LinkedHashMap<>();
        private final Map<String, Model> models = new LinkedHashMap<>();
        private boolean battleStarted;
        private int schemaVersion = 1;
        private final Map<String, Long> consoleChars = new HashMap<>();
        // Issue #152: paint cap is per robot (as documented and as
        // the engine enforces), not shared across both robots.
        private final Map<String, Long> paintOps = new HashMap<>();
        private boolean battleEnded;
        private long eventCount;
        private String endReason;
        private List<BattleResult> claimedResults;
        private int currentRound;
        private int roundsStarted;
        private int roundsEnded;
        private boolean inRound;
        private boolean matchKilled;
        private int consecutiveDraws;
        private boolean lastRoundDrawn;
        private long lastTurn = -1;
        private long snapshotsThisRound;
        private int phase = -1;
        private boolean roundShouldHaveEnded;
        private boolean drainAppliedThisTurn;
        private final Set<String> alive = new HashSet<>();
        private final Map<String, Long> deathTurns = new HashMap<>();
        /** Damage dealt this round, attacker -> victim -> amount. */
        private final Map<String, Map<String, Double>> roundDamage =
                new HashMap<>();
        /** Shots in flight this round, owner -> tracked shots. */
        private final Map<String, List<ShotState>> unmatchedShots =
                new HashMap<>();
        /** Shared inactivity model (engine spec section 13). */
        private long inactiveTurns;
        private double energyLossAccumulator;
        private final Map<String, Long> debugEvents = new HashMap<>();
        private final Map<String, Long> robotErrorEvents = new HashMap<>();
        private final Map<String, Death> pendingBulletDeaths =
                new HashMap<>();
        private final Map<String, Death> pendingRamDeaths = new HashMap<>();
        /** Clearly fatal wall damage whose death event is still due. */
        private final Set<String> fatalWallDeathDue = new HashSet<>();
        private final List<ScanCheck> scanChecks = new ArrayList<>();

        State(UUID battleId, BattleConfig config,
              List<String> expectedParticipants) {
            this.battleId = battleId;
            this.config = config;
            this.expectedParticipants = List.copyOf(expectedParticipants);
        }

        void accept(JsonNode event, long line) throws IOException {
            if (!event.isObject()) {
                throw fail(line, "event is not a JSON object");
            }
            String type = text(event, "type");
            if (type == null || !KNOWN_TYPES.contains(type)) {
                throw fail(line, "unknown event type " + type);
            }
            checkKnownFields(event, KNOWN_FIELDS.get(type), type, line);
            String eventBattleId = text(event, "battleId");
            if (!battleId.toString().equals(eventBattleId)) {
                throw fail(line, type + " for wrong battle " + eventBattleId
                        + " (expected " + battleId + ")");
            }
            if (battleEnded) {
                // Capture events are emitted from robot threads
                // behind a check-then-write race with
                // battle_ended; a console/paint/debug/robot_error
                // line landing just after it is score-neutral and
                // must not void a legally played battle as
                // invalid_recording. Anything else after
                // battle_ended is still rejected.
                if (type.equals("console") || type.equals("paint")
                        || type.equals("debug_properties")
                        || type.equals("robot_error")) {
                    return;
                }
                throw fail(line, "event after battle_ended");
            }
            eventCount++;
            // A clearly fatal wall hit is followed immediately by
            // the death event in the engine (same movement step);
            // robot_error comes from a robot thread and may
            // interleave anywhere.
            if (!fatalWallDeathDue.isEmpty()
                    && !"death".equals(type)
                    && !"robot_error".equals(type)
                    && !"console".equals(type)
                    && !"paint".equals(type)
                    && !"debug_properties".equals(type)) {
                throw fail(line, type + " after fatal wall_hit without "
                        + "the death of " + fatalWallDeathDue);
            }
            switch (type) {
                case "battle_started" -> battleStarted(event, line);
                case "round_started" -> roundStarted(event, line);
                case "turn" -> turn(event, line);
                case "round_ended" -> roundEnded(event, line);
                case "battle_ended" -> battleEnded(event, line);
                case "match_killed" -> matchKilled(event, line);
                case "shot" -> shot(event, line);
                case "bullet_hit" -> bulletHit(event, line);
                case "bullet_hit_bullet" -> bulletHitBullet(event, line);
                case "bullet_missed" -> bulletMissed(event, line);
                case "robot_hit" -> robotHit(event, line);
                case "wall_hit" -> wallHit(event, line);
                case "death" -> death(event, line);
                case "scan" -> scan(event, line);
                case "skipped_turn" -> skippedTurn(event, line);
                case "robot_error" -> robotError(event, line);
                case "console" -> console(event, line);
                case "paint" -> paint(event, line);
                case "debug_properties" -> debugProperties(event, line);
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
            if ("completed".equals(endReason)) {
                if (matchKilled) {
                    throw new IOException("completed battle contains "
                            + "match_killed");
                }
                if (roundsStarted != config.rounds()) {
                    throw new IOException("completed battle played "
                            + roundsStarted + " rounds, expected "
                            + config.rounds());
                }
            } else { // inconclusive
                if (!matchKilled) {
                    throw new IOException("inconclusive battle has no "
                            + "match_killed event");
                }
                if (roundsStarted >= config.rounds()) {
                    throw new IOException("inconclusive battle played all "
                            + roundsStarted + " rounds");
                }
                if (config.maxConsecutiveDraws() <= 0
                        || consecutiveDraws < config.maxConsecutiveDraws()
                        || !lastRoundDrawn) {
                    throw new IOException("inconclusive battle after "
                            + consecutiveDraws + " consecutive drawn "
                            + "rounds, expected at least "
                            + config.maxConsecutiveDraws());
                }
            }
            for (BattleResult claimed : claimedResults) {
                checkClaimed(claimed);
            }
            return claimedResults;
        }

        private void battleStarted(JsonNode event, long line)
                throws IOException {
            if (battleStarted) {
                throw fail(line, "second battle_started");
            }
            if (eventCount != 1) {
                throw fail(line, "battle_started is not the first event");
            }
            JsonNode version = event.path("schemaVersion");
            if (!version.isMissingNode()) {
                if (!version.isIntegralNumber()
                        || version.asLong() < 1
                        || version.asLong() > MAX_SCHEMA_VERSION) {
                    throw fail(line, "unsupported recording schemaVersion "
                            + version.asText());
                }
                schemaVersion = version.asInt();
            }
            JsonNode recorded = event.path("config");
            if (!recorded.isObject()) {
                throw fail(line, "battle_started without config");
            }
            checkKnownFields(recorded, Set.of("battlefieldWidth",
                    "battlefieldHeight", "rounds", "maxTurnsPerRound",
                    "gunCoolingRate", "inactivityTime",
                    "maxConsecutiveDraws", "sentryBorderSize",
                    "hideEnemyNames", "initialEnergy", "robotSize",
                    "initialGunHeat", "bulletWallMargin",
                    "bulletExplosionTurns"), "config", line);
            checkConfigInt(recorded, "rounds", config.rounds(), line);
            checkConfigInt(recorded, "battlefieldWidth",
                    config.battlefieldWidth(), line);
            checkConfigInt(recorded, "battlefieldHeight",
                    config.battlefieldHeight(), line);
            checkConfigInt(recorded, "maxTurnsPerRound",
                    config.maxTurnsPerRound(), line);
            checkConfigDouble(recorded, "gunCoolingRate",
                    config.gunCoolingRate(), line);
            checkConfigLong(recorded, "inactivityTime",
                    config.inactivityTime(), line);
            checkConfigInt(recorded, "maxConsecutiveDraws",
                    config.maxConsecutiveDraws(), line);
            checkConfigDouble(recorded, "initialEnergy",
                    config.initialEnergy(), line);
            checkConfigDouble(recorded, "robotSize",
                    config.robotSize(), line);
            checkConfigDouble(recorded, "initialGunHeat",
                    config.initialGunHeat(), line);
            // Remaining recorded config, bound when present. The
            // seed is deliberately not checked (no longer recorded).
            checkConfigIntIfPresent(recorded, "sentryBorderSize",
                    config.sentryBorderSize(), line);
            checkConfigDoubleIfPresent(recorded, "bulletWallMargin",
                    config.bulletWallMargin(), line);
            checkConfigIntIfPresent(recorded, "bulletExplosionTurns",
                    config.bulletExplosionTurns(), line);
            JsonNode hide = recorded.path("hideEnemyNames");
            if (!hide.isMissingNode()
                    && (!hide.isBoolean()
                            || hide.asBoolean() != config.hideEnemyNames())) {
                throw fail(line, "recorded config hideEnemyNames="
                        + hide.asText() + ", expected "
                        + config.hideEnemyNames());
            }
            JsonNode names = event.path("participants");
            if (!names.isArray() || names.size() != expectedParticipants.size()) {
                throw fail(line, "battle_started participants do not match "
                        + "expected " + expectedParticipants);
            }
            for (int i = 0; i < names.size(); i++) {
                String participant = names.get(i).isTextual()
                        ? names.get(i).asText() : null;
                if (!expectedParticipants.get(i).equals(participant)) {
                    throw fail(line, "battle_started participant " + i
                            + " is " + participant + ", expected "
                            + expectedParticipants.get(i));
                }
                scores.put(participant, new Score());
                models.put(participant, new Model());
            }
            checkParticipantDetails(event, line);
            battleStarted = true;
        }

        private void roundStarted(JsonNode event, long line)
                throws IOException {
            if (!battleStarted) {
                throw fail(line, "round_started before battle_started");
            }
            if (inRound) {
                throw fail(line, "round_started inside round " + currentRound
                        + " without round_ended");
            }
            if (matchKilled) {
                throw fail(line, "round_started after match_killed");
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
            snapshotsThisRound = 0;
            phase = -1;
            roundShouldHaveEnded = false;
            drainAppliedThisTurn = false;
            alive.clear();
            alive.addAll(expectedParticipants);
            deathTurns.clear();
            roundDamage.clear();
            unmatchedShots.clear();
            inactiveTurns = 0;
            energyLossAccumulator = 0;
            pendingBulletDeaths.clear();
            pendingRamDeaths.clear();
            fatalWallDeathDue.clear();
            scanChecks.clear();
            for (Model model : models.values()) {
                model.hasPrev = false;
                model.energy = config.initialEnergy();
                model.heatStart = config.initialGunHeat();
                model.aliveAtTurnStart = true;
                model.resetTurnFlags();
            }
        }

        private void shot(JsonNode event, long line) throws IOException {
            long turn = requireTurnEvent(event, line, "shot", PHASE_SHOT);
            String robot = text(event, "robot");
            requireParticipant(robot, line, "shot");
            Model model = models.get(robot);
            if (!alive.contains(robot)) {
                throw fail(line, "shot by dead robot " + robot);
            }
            if (model.shotThisTurn) {
                throw fail(line, robot + " fires twice in turn " + turn);
            }
            if (model.heatStart > TOL) {
                throw fail(line, robot + " fires with hot gun (heat "
                        + model.heatStart + ") in turn " + turn);
            }
            double power = checkPower(event, "power", line);
            if (power > model.energy + TOL) {
                throw fail(line, robot + " shot power " + power
                        + " exceeds energy " + model.energy);
            }
            if (power < Math.min(0.1, model.energy) - TOL) {
                throw fail(line, robot + " shot power " + power
                        + " below minimum for energy " + model.energy);
            }
            double x = number(event, "x", line);
            double y = number(event, "y", line);
            double heading = number(event, "heading", line);
            checkHeading(heading, line, "shot");
            if (model.hasPrev) {
                if (Math.hypot(x - model.prevX, y - model.prevY) > TOL) {
                    throw fail(line, robot + " shot origin (" + x + ", "
                            + y + ") is not its previous position ("
                            + model.prevX + ", " + model.prevY + ")");
                }
            } else {
                double margin = config.robotSize();
                if (x < margin - TOL
                        || x > config.battlefieldWidth() - margin + TOL
                        || y < margin - TOL
                        || y > config.battlefieldHeight() - margin + TOL) {
                    throw fail(line, robot + " shot origin (" + x + ", "
                            + y + ") outside spawn bounds");
                }
            }
            model.shotThisTurn = true;
            model.shotPower = power;
            model.energy = Math.max(0, model.energy - power);
            addEnergyLoss(power);
            unmatchedShots.computeIfAbsent(robot, k -> new ArrayList<>())
                    .add(new ShotState(power, turn, x, y, heading));
        }

        private void bulletHit(JsonNode event, long line) throws IOException {
            requireTurnEvent(event, line, "bullet_hit", PHASE_BULLET);
            String shooter = text(event, "shooter");
            String victim = text(event, "victim");
            requireParticipant(shooter, line, "bullet_hit");
            requireParticipant(victim, line, "bullet_hit");
            if (shooter.equals(victim)) {
                throw fail(line, "bullet_hit shooter equals victim");
            }
            long turn = longField(event, "turn", line);
            double power = checkPower(event, "power", line);
            Model victimPrev = models.get(victim);
            consumeShot(shooter, power, line, "bullet_hit", shot -> {
                // Trajectory (issue #156): the bullet segment this
                // turn must pass through the victim's pre-move box.
                // Turn 0 has no previous snapshot (spawn position
                // unrecorded), so geometry is unchecked there.
                if (!victimPrev.hasPrev) {
                    return true;
                }
                double[] from = shot.positionAfter(turn - shot.turn());
                double[] to = shot.positionAfter(turn - shot.turn() + 1);
                return segmentHitsBox(from[0], from[1], to[0], to[1],
                        victimPrev.prevX, victimPrev.prevY,
                        config.robotSize() / 2 + 0.05);
            }, shot -> {
                // Ambiguity: two same-power bullets can both have
                // segments through the victim box on the killing
                // turn (engine processes bullets shuffled; the
                // survivor flies on into the snapshot). Consuming
                // the older first-match leaves the wrong
                // trajectory tracked and the snapshot bullet then
                // matches nothing -> invalid_recording for a legal
                // battle. Prefer the bullet whose endpoint is
                // inside the box: the one that entered this turn,
                // not the one already passing through/out.
                if (!victimPrev.hasPrev) {
                    return false;
                }
                double[] to = shot.positionAfter(turn - shot.turn() + 1);
                double half = config.robotSize() / 2 + 0.05;
                return Math.abs(to[0] - victimPrev.prevX) <= half
                        && Math.abs(to[1] - victimPrev.prevY) <= half;
            }, "bullet_hit trajectory does not reach victim");
            Death pending = pendingBulletDeaths.get(victim);
            if (!alive.contains(victim) && pending == null) {
                throw fail(line, "bullet_hit on dead robot " + victim);
            }
            Model victimModel = models.get(victim);
            double energyBefore = victimModel.energy;
            double fullDamage = 4 * power
                    + (power > 1 ? 2 * (power - 1) : 0);
            double credited = Math.min(fullDamage,
                    Math.max(0, energyBefore));
            double damage = number(event, "damage", line);
            if (Math.abs(damage - credited) > TOL) {
                throw fail(line, "bullet_hit damage " + damage
                        + " is not min(full " + fullDamage
                        + ", victim energy " + energyBefore + ")");
            }
            double victimEnergy = number(event, "victimEnergy", line);
            double expectedVictimEnergy =
                    Math.max(0, energyBefore - fullDamage);
            if (Math.abs(victimEnergy - expectedVictimEnergy) > TOL) {
                throw fail(line, "bullet_hit victimEnergy " + victimEnergy
                        + " does not match modelled " + expectedVictimEnergy
                        + " (energy discontinuity)");
            }
            if (pending != null) {
                if (!shooter.equals(pending.killer())) {
                    throw fail(line, "bullet death of " + victim
                            + " credited to " + pending.killer()
                            + " but bullet_hit shooter is " + shooter);
                }
                if (energyBefore > fullDamage + TOL
                        || victimEnergy > TOL) {
                    throw fail(line, "bullet death of " + victim
                            + " not explained by fatal damage (energy "
                            + energyBefore + ", full damage " + fullDamage
                            + ")");
                }
                pendingBulletDeaths.remove(victim);
            } else if (energyBefore <= fullDamage - TOL) {
                throw fail(line, "fatal bullet_hit on " + victim
                        + " without a preceding death event");
            }
            Score score = scores.get(shooter);
            score.bulletDamage += damage;
            score.bulletHits++;
            addRoundDamage(shooter, victim, damage);
            if (pending != null && pending.killerAlive()) {
                score.bulletKillBonus += 0.2 * roundDamage
                        .getOrDefault(shooter, Map.of())
                        .getOrDefault(victim, 0.0);
            }
            addEnergyLoss(credited);
            // Hit bonus is paid even to a dead shooter (bullet in
            // flight); it is the only energy increase allowed.
            models.get(shooter).energy += 3 * power;
            victimModel.energy = expectedVictimEnergy;
        }

        private void bulletHitBullet(JsonNode event, long line)
                throws IOException {
            requireTurnEvent(event, line, "bullet_hit_bullet", PHASE_BULLET);
            String a = text(event, "robotA");
            String b = text(event, "robotB");
            requireParticipant(a, line, "bullet_hit_bullet");
            requireParticipant(b, line, "bullet_hit_bullet");
            if (a.equals(b)) {
                throw fail(line, "bullet_hit_bullet with same robot twice");
            }
            long turn = longField(event, "turn", line);
            double powerA = checkPower(event, "powerA", line);
            double powerB = checkPower(event, "powerB", line);
            checkPosition(event, line);
            double hitX = number(event, "x", line);
            double hitY = number(event, "y", line);
            // Both segments this turn must actually cross, at the
            // recorded (rewound) position of robotA's bullet.
            // Candidate pairs are tiered (exact crossing, then
            // rounding-distance, then collinear) so a merely
            // collinear bystander bullet is not consumed in place
            // of the one that really crossed.
            ShotState shotA = null;
            ShotState shotB = null;
            for (int tier = 0; tier < 3 && shotA == null; tier++) {
                for (ShotState candidateA : unmatchedShots
                        .getOrDefault(a, List.of())) {
                    if (Math.abs(candidateA.power() - powerA) > EPS) {
                        continue;
                    }
                    double[] aFrom = candidateA.positionAfter(
                            turn - candidateA.turn());
                    if (Math.hypot(aFrom[0] - hitX, aFrom[1] - hitY)
                            > 0.05) {
                        continue;
                    }
                    double[] aTo = candidateA.positionAfter(
                            turn - candidateA.turn() + 1);
                    for (ShotState candidateB : unmatchedShots
                            .getOrDefault(b, List.of())) {
                        if (Math.abs(candidateB.power() - powerB) > EPS) {
                            continue;
                        }
                        double[] bFrom = candidateB.positionAfter(
                                turn - candidateB.turn());
                        double[] bTo = candidateB.positionAfter(
                                turn - candidateB.turn() + 1);
                        // The other bullet's most recent segment may
                        // be last turn's (not yet processed).
                        double[] bPrevFrom = candidateB.positionAfter(
                                turn - candidateB.turn() - 1);
                        boolean prev = turn > candidateB.turn();
                        // Near-collinear head-on crossings are
                        // decided by sub-rounding offsets in the
                        // engine, so accept segments within
                        // recording-rounding distance, not only
                        // exact intersections.
                        boolean match = switch (tier) {
                            case 0 -> segmentsIntersect(aFrom, aTo,
                                            bFrom, bTo)
                                    || (prev && segmentsIntersect(
                                            aFrom, aTo, bPrevFrom, bFrom));
                            case 1 -> segmentsNear(aFrom, aTo, bFrom, bTo)
                                    || (prev && segmentsNear(aFrom, aTo,
                                            bPrevFrom, bFrom));
                            default -> collinearTrajectories(candidateA,
                                    candidateB, aFrom);
                        };
                        if (match) {
                            shotA = candidateA;
                            shotB = candidateB;
                            break;
                        }
                    }
                    if (shotA != null) {
                        break;
                    }
                }
            }
            if (shotA == null) {
                throw fail(line, "bullet_hit_bullet trajectories do "
                        + "not cross at the recorded position");
            }
            unmatchedShots.get(a).remove(shotA);
            unmatchedShots.get(b).remove(shotB);
        }

        private void bulletMissed(JsonNode event, long line)
                throws IOException {
            requireTurnEvent(event, line, "bullet_missed", PHASE_BULLET);
            String shooter = text(event, "shooter");
            requireParticipant(shooter, line, "bullet_missed");
            long turn = longField(event, "turn", line);
            // Ambiguity: a surviving bullet can end this turn
            // just short of the exact wall margin (e.g. y=596.96
            // vs margin 597) yet inside the +0.05 recording
            // tolerance below, while another bullet of the same
            // shooter actually crosses the margin and is the one
            // that missed. First-match consumption then eats the
            // survivor's tracked shot and its snapshot bullet
            // matches nothing -> invalid_recording for a legal
            // battle (AugurLab vs Shadow, 2026-12-09; same class
            // as the bullet_hit ambiguity). Consume the candidate
            // with the greatest penetration past the exact margin
            // instead: the bullet that really reached the wall.
            consumeShotBest(shooter, line, "bullet_missed", shot -> {
                double[] to = shot.positionAfter(turn - shot.turn() + 1);
                double margin = config.bulletWallMargin() + 0.05;
                return to[0] <= margin
                        || to[0] >= config.battlefieldWidth() - margin
                        || to[1] <= margin
                        || to[1] >= config.battlefieldHeight() - margin;
            }, shot -> {
                double[] to = shot.positionAfter(turn - shot.turn() + 1);
                double margin = config.bulletWallMargin();
                return Math.max(
                        Math.max(margin - to[0],
                                to[0] - (config.battlefieldWidth()
                                        - margin)),
                        Math.max(margin - to[1],
                                to[1] - (config.battlefieldHeight()
                                        - margin)));
            }, "bullet_missed trajectory does not reach a wall");
        }

        private void wallHit(JsonNode event, long line) throws IOException {
            requireTurnEvent(event, line, "wall_hit", PHASE_WALL);
            String robot = text(event, "robot");
            requireParticipant(robot, line, "wall_hit");
            Model model = models.get(robot);
            if (!alive.contains(robot)) {
                throw fail(line, "wall_hit by dead robot " + robot);
            }
            if (model.wallThisTurn) {
                throw fail(line, robot + " hits a wall twice in one turn");
            }
            double damage = number(event, "damage", line);
            if (damage < -TOL || damage > 3 + TOL) {
                throw fail(line, "wall_hit damage " + damage
                        + " outside [0, 3]");
            }
            // Damage is max(|v|/2-1, 0) (advanced) or 0 (basic);
            // |v| this turn is at most |prev v| + acceleration.
            double prevSpeed = model.hasPrev
                    ? Math.abs(model.prevVelocity) : 0;
            double maxDamage = Math.max(0,
                    Math.min(8, prevSpeed + 1) / 2 - 1);
            if (damage > maxDamage + TOL) {
                throw fail(line, "wall_hit damage " + damage
                        + " exceeds bound " + maxDamage
                        + " for previous velocity "
                        + model.prevVelocity);
            }
            model.wallThisTurn = true;
            model.wallDamage = damage;
            model.energyBeforeWall = model.energy;
            model.energy = Math.max(0, model.energy - damage);
            if (damage >= model.energyBeforeWall + TOL) {
                fatalWallDeathDue.add(robot);
            }
        }

        private void robotHit(JsonNode event, long line) throws IOException {
            requireTurnEvent(event, line, "robot_hit", PHASE_RAM);
            String a = text(event, "robotA");
            String b = text(event, "robotB");
            requireParticipant(a, line, "robot_hit");
            requireParticipant(b, line, "robot_hit");
            if (!expectedParticipants.get(0).equals(a)
                    || !expectedParticipants.get(1).equals(b)) {
                throw fail(line, "robot_hit robots " + a + "/" + b
                        + " are not the participants in order");
            }
            Model modelA = models.get(a);
            Model modelB = models.get(b);
            if (modelA.ramThisTurn || modelB.ramThisTurn) {
                throw fail(line, "second robot_hit in one turn");
            }
            for (String robot : List.of(a, b)) {
                if (!alive.contains(robot)
                        && !pendingRamDeaths.containsKey(robot)) {
                    throw fail(line, "robot_hit involving dead robot "
                            + robot);
                }
            }
            if (modelA.hasPrev && modelB.hasPrev) {
                double prevDistance = Math.hypot(
                        modelA.prevX - modelB.prevX,
                        modelA.prevY - modelB.prevY);
                double maxDistance = config.robotSize() + 16;
                if (prevDistance > maxDistance + TOL) {
                    throw fail(line, "robot_hit with previous distance "
                            + prevDistance + " over " + maxDistance);
                }
            }
            boolean aRams = boolField(event, "aRams", line);
            boolean bRams = boolField(event, "bRams", line);
            // Score first (engine order): both rams' dealt damage
            // enters the round map before either kill bonus.
            double dealtToB = aRams
                    ? Math.min(0.6, Math.max(0, modelB.energy)) : 0;
            double dealtToA = bRams
                    ? Math.min(0.6, Math.max(0, modelA.energy)) : 0;
            if (aRams) {
                scores.get(a).ramDamage += 2 * dealtToB;
                if (dealtToB < 0.6) {
                    scores.get(a).tolerance += 0.02;
                }
                addRoundDamage(a, b, dealtToB);
            }
            if (bRams) {
                scores.get(b).ramDamage += 2 * dealtToA;
                if (dealtToA < 0.6) {
                    scores.get(b).tolerance += 0.02;
                }
                addRoundDamage(b, a, dealtToA);
            }
            resolveRamVictim(a, b, bRams, modelA, line);
            resolveRamVictim(b, a, aRams, modelB, line);
            addEnergyLoss(Math.min(0.6, Math.max(0, modelA.energy)));
            addEnergyLoss(Math.min(0.6, Math.max(0, modelB.energy)));
            modelA.energy = Math.max(0, modelA.energy - 0.6);
            modelB.energy = Math.max(0, modelB.energy - 0.6);
            modelA.ramThisTurn = true;
            modelB.ramThisTurn = true;
        }

        private void resolveRamVictim(String victim, String other,
                                      boolean otherRams, Model victimModel,
                                      long line) throws IOException {
            Death pending = pendingRamDeaths.remove(victim);
            double energyBefore = victimModel.energy;
            if (pending != null) {
                String expectedKiller = otherRams ? other : null;
                if (expectedKiller == null
                        ? pending.killer() != null
                        : !expectedKiller.equals(pending.killer())) {
                    throw fail(line, "ram death of " + victim
                            + " credited to " + pending.killer()
                            + " but robot_hit ram flags say "
                            + expectedKiller);
                }
                if (energyBefore > 0.6 + TOL) {
                    throw fail(line, "ram death of " + victim
                            + " not explained by fatal damage (energy "
                            + energyBefore + ")");
                }
                if (pending.killer() != null && pending.killerAlive()) {
                    scores.get(pending.killer()).ramKillBonus += 0.3
                            * roundDamage
                                    .getOrDefault(pending.killer(), Map.of())
                                    .getOrDefault(victim, 0.0);
                }
            } else if (energyBefore <= 0.6 - TOL) {
                throw fail(line, "fatal robot_hit on " + victim
                        + " without a preceding death event");
            }
        }

        private void death(JsonNode event, long line) throws IOException {
            String robot = text(event, "robot");
            requireParticipant(robot, line, "death");
            String cause = text(event, "cause");
            if (cause == null || !DEATH_CAUSES.contains(cause)) {
                throw fail(line, "death with unknown cause " + cause);
            }
            int deathPhase = switch (cause) {
                case "bullet" -> PHASE_BULLET;
                case "wall" -> PHASE_WALL;
                case "ram" -> PHASE_RAM;
                default -> PHASE_INACTIVITY;
            };
            long turn = requireTurnEvent(event, line, "death", deathPhase);
            String killer = nullableText(event, "killer", line);
            if (killer != null) {
                requireParticipant(killer, line, "death");
                if (killer.equals(robot)) {
                    throw fail(line, robot + " killed by itself");
                }
            }
            String other = expectedParticipants.get(0).equals(robot)
                    ? expectedParticipants.get(1)
                    : expectedParticipants.get(0);
            switch (cause) {
                case "bullet", "ram" -> {
                    if ("bullet".equals(cause) && !other.equals(killer)) {
                        throw fail(line, "bullet death of " + robot
                                + " must credit killer " + other
                                + ", got " + killer);
                    }
                    if ("ram".equals(cause) && killer != null
                            && !other.equals(killer)) {
                        throw fail(line, "ram death of " + robot
                                + " credited to non-opponent " + killer);
                    }
                }
                default -> {
                    if (killer != null) {
                        throw fail(line, cause + " death of " + robot
                                + " must have no killer, got " + killer);
                    }
                }
            }
            if (!alive.remove(robot)) {
                throw fail(line, robot + " dies twice in round "
                        + currentRound);
            }
            Model model = models.get(robot);
            model.diedCauseThisTurn = cause;
            deathTurns.put(robot, turn);
            // A death counts as 10 toward the inactivity reset.
            // Inactivity deaths are handled below (the drain must
            // be due before the reset it causes).
            if (!"inactivity".equals(cause)) {
                addEnergyLoss(10);
            }
            // Whether the killer was alive at the death (the engine
            // pays no kill bonus to a dead killer, e.g. a bullet in
            // flight from a dead shooter) is captured now; the
            // bonus itself is scored when the cause event resolves.
            boolean killerAlive = killer != null && alive.contains(killer);
            switch (cause) {
                case "bullet" -> pendingBulletDeaths.put(robot,
                        new Death(robot, killer, cause, killerAlive));
                case "ram" -> pendingRamDeaths.put(robot,
                        new Death(robot, killer, cause, killerAlive));
                case "wall" -> {
                    if (!model.wallThisTurn
                            || model.wallDamage
                                    < model.energyBeforeWall - TOL) {
                        throw fail(line, "wall death of " + robot
                                + " not explained by fatal wall damage");
                    }
                    fatalWallDeathDue.remove(robot);
                }
                case "inactivity" -> {
                    if (!drainAppliedThisTurn
                            && inactiveTurns <= config.inactivityTime()) {
                        throw fail(line, "inactivity death of " + robot
                                + " but the shared inactivity counter ("
                                + inactiveTurns + ") has not exceeded "
                                + config.inactivityTime());
                    }
                    if (turn <= config.inactivityTime()) {
                        throw fail(line, "inactivity death of " + robot
                                + " at turn " + turn + ", not after "
                                + "inactivityTime "
                                + config.inactivityTime());
                    }
                    applyDrain();
                    addEnergyLoss(10);
                    if (model.preDrainEnergy > 0.1 + TOL) {
                        throw fail(line, "inactivity death of " + robot
                                + " with energy " + model.preDrainEnergy
                                + " over the 0.1 drain");
                    }
                }
                default -> throw fail(line, "unhandled death cause " + cause);
            }
        }

        /** Applies the 0.1 drain to every robot alive at drain time. */
        private void applyDrain() {
            if (drainAppliedThisTurn) {
                return;
            }
            drainAppliedThisTurn = true;
            for (String name : expectedParticipants) {
                Model model = models.get(name);
                boolean eligible = alive.contains(name)
                        || "inactivity".equals(model.diedCauseThisTurn);
                if (eligible) {
                    model.preDrainEnergy = model.energy;
                    model.energy = Math.max(0, model.energy - 0.1);
                }
            }
        }

        /**
         * Shared inactivity accumulator (issue #156): firing,
         * bullet/ram damage and deaths feed it; every 10 resets
         * the counter. A small epsilon covers 4-decimal recording
         * rounding of the summed losses.
         */
        private void addEnergyLoss(double amount) {
            energyLossAccumulator += amount;
            while (energyLossAccumulator >= 10 - 0.005) {
                energyLossAccumulator = Math.max(0,
                        energyLossAccumulator - 10);
                inactiveTurns = 0;
            }
        }

        private void scan(JsonNode event, long line) throws IOException {
            requireTurnEvent(event, line, "scan", PHASE_SCAN);
            String scanner = text(event, "scanner");
            String target = text(event, "target");
            requireParticipant(scanner, line, "scan");
            requireParticipant(target, line, "scan");
            if (scanner.equals(target)) {
                throw fail(line, "scan of itself by " + scanner);
            }
            if (!alive.contains(scanner) || !alive.contains(target)) {
                throw fail(line, "scan involving dead robot "
                        + scanner + "/" + target);
            }
            Model model = models.get(scanner);
            if (model.scannedThisTurn) {
                throw fail(line, scanner + " scans twice in one turn");
            }
            model.scannedThisTurn = true;
            double distance = number(event, "distance", line);
            double diagonal = Math.hypot(config.battlefieldWidth(),
                    config.battlefieldHeight());
            if (distance < -TOL || distance > diagonal + TOL
                    || distance > 1200 + TOL) {
                throw fail(line, "scan distance " + distance
                        + " outside arena diagonal");
            }
            scanChecks.add(new ScanCheck(scanner, target, distance));
        }

        private void skippedTurn(JsonNode event, long line)
                throws IOException {
            requireTurnEvent(event, line, "skipped_turn", PHASE_SKIPPED);
            String robot = text(event, "robot");
            requireParticipant(robot, line, "skipped_turn");
            if (!alive.contains(robot)) {
                throw fail(line, "skipped_turn for dead robot " + robot);
            }
            Model model = models.get(robot);
            if (model.skippedThisTurn) {
                throw fail(line, robot + " skips twice in one turn");
            }
            model.skippedThisTurn = true;
        }

        private void robotError(JsonNode event, long line)
                throws IOException {
            // A robot thread can throw in a round/battle end
            // handler, after round_ended, and a skipped robot's
            // thread runs concurrently with the turn simulation:
            // exempt from phase order, loosely bound otherwise.
            if (!battleStarted) {
                throw fail(line, "robot_error before battle_started");
            }
            int round = intField(event, "round", line);
            if (round < 1 || round > config.rounds()) {
                throw fail(line, "robot_error for round " + round);
            }
            if (longField(event, "turn", line) < 0) {
                throw fail(line, "robot_error with negative turn");
            }
            String robot = text(event, "robot");
            requireParticipant(robot, line, "robot_error");
            long errors = robotErrorEvents.merge(robot, 1L, Long::sum);
            if (errors > 50_000) {
                throw fail(line, "robot_error events over per-robot "
                        + "cap for " + robot);
            }
            String error = text(event, "error");
            if (error != null && error.length() > 512) {
                throw fail(line, "robot_error error over 512 chars");
            }
            JsonNode trace = event.path("stackTrace");
            if (!trace.isMissingNode()
                    && (!trace.isTextual()
                            || trace.asText().length() > 4096)) {
                throw fail(line, "robot_error stackTrace over 4096 chars");
            }
        }

        private void requireSchemaV2(JsonNode event, String type, long line)
                throws IOException {
            if (!battleStarted) {
                throw fail(line, type + " before battle_started");
            }
            if (schemaVersion < 2) {
                throw fail(line, type + " in schema v" + schemaVersion
                        + " recording");
            }
            int round = intField(event, "round", line);
            if (round < 1 || round > config.rounds()) {
                throw fail(line, type + " for round " + round);
            }
            if (longField(event, "turn", line) < 0) {
                throw fail(line, type + " with negative turn");
            }
        }

        private void console(JsonNode event, long line) throws IOException {
            requireSchemaV2(event, "console", line);
            String robot = text(event, "robot");
            requireParticipant(robot, line, "console");
            String text = text(event, "text");
            if (text == null || text.length() > 512) {
                throw fail(line, "console text missing or over 512 chars");
            }
            // Charge the newline too (issue #152): empty lines
            // must count against the budget, matching the engine.
            long total = consoleChars.merge(robot,
                    (long) text.length() + 1, Long::sum);
            if (total > 32_768) {
                throw fail(line, "console output over per-robot cap for "
                        + robot);
            }
        }

        private void paint(JsonNode event, long line) throws IOException {
            requireSchemaV2(event, "paint", line);
            String robot = text(event, "robot");
            requireParticipant(robot, line, "paint");
            JsonNode ops = event.path("ops");
            if (!ops.isArray() || ops.isEmpty() || ops.size() > 100) {
                throw fail(line, "paint ops missing, empty, or over 100");
            }
            long totalOps = paintOps.merge(robot,
                    (long) ops.size(), Long::sum);
            if (totalOps > 50_000) {
                throw fail(line, "paint ops over per-robot cap for "
                        + robot);
            }
            for (JsonNode op : ops) {
                checkKnownFields(op, Set.of("op", "x", "y", "x1", "y1",
                        "x2", "y2", "w", "h", "width", "start", "extent",
                        "color", "text", "points", "fill", "fontSize",
                        "dash", "clip"),
                        "paint op", line);
                String kind = text(op, "op");
                if (kind == null || !PAINT_OPS.contains(kind)) {
                    throw fail(line, "unknown paint op " + kind);
                }
                checkPaintColor(op, line);
                for (String field : List.of("x", "y", "x1", "y1", "x2",
                        "y2", "w", "h", "width", "start", "extent",
                        "fontSize")) {
                    JsonNode value = op.path(field);
                    if (!value.isMissingNode()
                            && (!value.isNumber()
                                    || Math.abs(value.asDouble()) > 10_000)) {
                        throw fail(line, "paint op " + kind + " field "
                                + field + " out of bounds");
                    }
                }
                if ("text".equals(kind)) {
                    String text = text(op, "text");
                    if (text == null || text.length() > 128) {
                        throw fail(line, "paint text over 128 chars");
                    }
                }
                JsonNode points = op.path("points");
                if (!points.isMissingNode()) {
                    if (!points.isArray() || points.size() > 64) {
                        throw fail(line, "paint points over 64");
                    }
                    // Same coordinate bound as every other paint
                    // field (issue #152); the engine drops ops
                    // outside it, points included.
                    for (JsonNode point : points) {
                        if (!point.isArray() || point.size() != 2
                                || !point.get(0).isNumber()
                                || !point.get(1).isNumber()
                                || Math.abs(point.get(0).asDouble())
                                        > 10_000
                                || Math.abs(point.get(1).asDouble())
                                        > 10_000) {
                            throw fail(line, "paint op " + kind
                                    + " point out of bounds");
                        }
                    }
                }
                JsonNode dash = op.path("dash");
                if (!dash.isMissingNode()) {
                    if (!dash.isArray() || dash.size() > 16) {
                        throw fail(line, "paint dash over 16 entries");
                    }
                    for (JsonNode entry : dash) {
                        if (!entry.isNumber()
                                || Math.abs(entry.asDouble()) > 10_000) {
                            throw fail(line,
                                    "paint dash entry out of bounds");
                        }
                    }
                }
                JsonNode clip = op.path("clip");
                if (!clip.isMissingNode()) {
                    if (!clip.isArray() || clip.size() != 4) {
                        throw fail(line, "paint clip not [x,y,w,h]");
                    }
                    for (JsonNode entry : clip) {
                        if (!entry.isNumber()
                                || Math.abs(entry.asDouble()) > 10_000) {
                            throw fail(line,
                                    "paint clip entry out of bounds");
                        }
                    }
                }
            }
        }

        private void debugProperties(JsonNode event, long line)
                throws IOException {
            requireSchemaV2(event, "debug_properties", line);
            String robot = text(event, "robot");
            requireParticipant(robot, line, "debug_properties");
            // Engine emits at most one per robot per round.
            long debugCount = debugEvents.merge(robot, 1L, Long::sum);
            if (debugCount > config.rounds()) {
                throw fail(line, "debug_properties events over "
                        + "per-robot cap for " + robot);
            }
            JsonNode props = event.path("properties");
            if (!props.isObject() || props.isEmpty() || props.size() > 32) {
                throw fail(line, "debug properties missing, empty, "
                        + "or over 32");
            }
            var fields = props.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (entry.getKey().length() > 128
                        || !entry.getValue().isTextual()
                        || entry.getValue().asText().length() > 128) {
                    throw fail(line, "debug property over bounds");
                }
            }
        }

        private void checkPaintColor(JsonNode op, long line)
                throws IOException {
            JsonNode color = op.path("color");
            if (!color.isMissingNode()
                    && (!color.isTextual()
                            || !color.asText().matches("#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?"))) {
                throw fail(line, "paint color not #rrggbb[aa]");
            }
        }

        private void turn(JsonNode event, long line) throws IOException {
            requireInRound("turn", line);
            int round = intField(event, "round", line);
            long turn = longField(event, "turn", line);
            if (round != currentRound) {
                throw fail(line, "turn for round " + round
                        + " while in round " + currentRound);
            }
            if (roundShouldHaveEnded) {
                throw fail(line, "turn " + turn + " after the round "
                        + "should have ended");
            }
            if (turn != lastTurn + 1) {
                throw fail(line, "turn numbers must be consecutive "
                        + "from 0 (saw " + turn + " after " + lastTurn
                        + ")");
            }
            if (turn >= config.maxTurnsPerRound()) {
                throw fail(line, "turn " + turn + " reaches "
                        + "maxTurnsPerRound " + config.maxTurnsPerRound());
            }
            if (!pendingBulletDeaths.isEmpty()
                    || !pendingRamDeaths.isEmpty()) {
                throw fail(line, "death without its cause event before "
                        + "the turn " + turn + " snapshot: "
                        + pendingBulletDeaths.keySet()
                        + pendingRamDeaths.keySet());
            }
            if (!fatalWallDeathDue.isEmpty()) {
                throw fail(line, "fatal wall_hit without death of "
                        + fatalWallDeathDue);
            }
            JsonNode robots = event.path("robots");
            if (!robots.isArray()
                    || robots.size() != expectedParticipants.size()) {
                throw fail(line, "turn snapshot must list every participant");
            }
            // Inactivity drain (issue #156): exact shared-counter
            // model. The drain is due iff the counter (after this
            // turn's energy-loss resets) exceeds inactivityTime;
            // it is never optional and never mid-firefight.
            boolean drainDue = drainAppliedThisTurn
                    || inactiveTurns > config.inactivityTime();
            if (drainDue && !drainAppliedThisTurn) {
                applyDrain();
                for (String name : expectedParticipants) {
                    Model model = models.get(name);
                    if (model.preDrainEnergy <= 0.1 - TOL
                            && alive.contains(name)) {
                        throw fail(line, name + " drained to death "
                                + "without an inactivity death event");
                    }
                }
            }
            Map<String, double[]> snapshotPositions = new HashMap<>();
            Map<String, double[]> snapshotRadar = new HashMap<>();
            for (int i = 0; i < robots.size(); i++) {
                JsonNode robot = robots.get(i);
                checkKnownFields(robot, Set.of("name", "alive", "x", "y",
                        "heading", "gunHeading", "radarHeading",
                        "prevRadarHeading", "velocity", "energy",
                        "gunHeat", "score", "colors"),
                        "turn robot", line);
                String name = text(robot, "name");
                if (!expectedParticipants.get(i).equals(name)) {
                    throw fail(line, "turn snapshot robot " + i + " is "
                            + name + ", expected "
                            + expectedParticipants.get(i));
                }
                checkSnapshotRobot(robot, name, turn, line);
                snapshotPositions.put(name, new double[]{
                        number(robot, "x", line),
                        number(robot, "y", line)});
                JsonNode prevRadar = robot.path("prevRadarHeading");
                double prevRadarDeg = prevRadar.isNumber()
                        ? prevRadar.asDouble()
                        : models.get(name).hasPrev
                                ? models.get(name).prevRadarHeading
                                : Double.NaN;
                snapshotRadar.put(name, new double[]{
                        number(robot, "radarHeading", line),
                        prevRadarDeg});
            }
            // Live robots do not overlap without a ram (issue #156).
            if (alive.size() == 2) {
                double[] a = snapshotPositions.get(
                        expectedParticipants.get(0));
                double[] b = snapshotPositions.get(
                        expectedParticipants.get(1));
                double dist = Math.hypot(a[0] - b[0], a[1] - b[1]);
                boolean ram = models.get(expectedParticipants.get(0))
                        .ramThisTurn;
                if (dist < TOL
                        || (dist < config.robotSize() - TOL && !ram)) {
                    throw fail(line, "live robots overlap at distance "
                            + dist + " without a robot_hit");
                }
            }
            for (ScanCheck check : scanChecks) {
                double[] scanner = snapshotPositions.get(check.scanner());
                double[] target = snapshotPositions.get(check.target());
                double actual = Math.hypot(scanner[0] - target[0],
                        scanner[1] - target[1]);
                if (Math.abs(actual - check.distance()) > 0.02) {
                    throw fail(line, "scan distance " + check.distance()
                            + " does not match snapshot distance "
                            + actual);
                }
                // Radar sweep arc (issue #156): the target box must
                // intersect the arc from prevRadarHeading to
                // radarHeading (or the frozen heading, rescan case).
                double[] radar = snapshotRadar.get(check.scanner());
                if (!Double.isNaN(radar[1])
                        && !scanArcHits(scanner, target, radar[1],
                                radar[0])) {
                    throw fail(line, "scan by " + check.scanner()
                            + " outside radar sweep arc "
                            + radar[1] + " -> " + radar[0]);
                }
            }
            checkSnapshotBullets(event, turn, line);
            checkExplosions(event, line);
            // Resync position/headings/velocity to the snapshot.
            // Energy and gun heat are NOT resynced (issue #156):
            // the modelled values carry forward, so per-turn
            // tolerance cannot accumulate into free energy or
            // faster cooling.
            for (int i = 0; i < robots.size(); i++) {
                JsonNode robot = robots.get(i);
                Model model = models.get(expectedParticipants.get(i));
                model.hasPrev = true;
                model.prevX = number(robot, "x", line);
                model.prevY = number(robot, "y", line);
                model.prevHeading = number(robot, "heading", line);
                model.prevGunHeading = number(robot, "gunHeading", line);
                model.prevRadarHeading =
                        number(robot, "radarHeading", line);
                model.prevVelocity = number(robot, "velocity", line);
                model.heatStart = model.nextHeat;
                model.aliveAtTurnStart = alive.contains(
                        expectedParticipants.get(i));
                model.resetTurnFlags();
            }
            scanChecks.clear();
            drainAppliedThisTurn = false;
            inactiveTurns++;
            phase = -1;
            lastTurn = turn;
            snapshotsThisRound++;
            if (alive.size() <= 1
                    || snapshotsThisRound >= config.maxTurnsPerRound()) {
                roundShouldHaveEnded = true;
            }
        }

        /** Radar arc-vs-target-box test, mirroring the engine. */
        private boolean scanArcHits(double[] scanner, double[] target,
                                    double prevRadarDeg,
                                    double radarDeg) {
            double sweep = normalizeRelativeDeg(radarDeg - prevRadarDeg);
            double ref = sweep == 0 ? radarDeg : prevRadarDeg;
            double half = config.robotSize() / 2;
            double min = Double.POSITIVE_INFINITY;
            double max = Double.NEGATIVE_INFINITY;
            double first = 0;
            for (int i = 0; i < 4; i++) {
                double cx = target[0] + (i % 2 == 0 ? -half : half);
                double cy = target[1] + (i < 2 ? -half : half);
                double rel = normalizeRelativeDeg(Math.toDegrees(
                        Math.atan2(cx - scanner[0], cy - scanner[1]))
                        - ref);
                if (i == 0) {
                    first = rel;
                } else {
                    while (rel - first > 180) {
                        rel -= 360;
                    }
                    while (rel - first < -180) {
                        rel += 360;
                    }
                }
                min = Math.min(min, rel);
                max = Math.max(max, rel);
            }
            double eps = 0.02;
            if (sweep > 0) {
                return min <= sweep + eps && max >= -eps;
            }
            if (sweep < 0) {
                return max >= sweep - eps && min <= eps;
            }
            return min <= eps && max >= -eps;
        }

        private static double normalizeRelativeDeg(double deg) {
            deg %= 360;
            if (deg > 180) {
                deg -= 360;
            } else if (deg < -180) {
                deg += 360;
            }
            return deg;
        }

        /** Checks one snapshot robot against the model. */
        private void checkSnapshotRobot(JsonNode robot, String name,
                                        long turn, long line)
                throws IOException {
            Model model = models.get(name);
            JsonNode colors = robot.path("colors");
            if (!colors.isMissingNode()) {
                if (schemaVersion < 2 || !colors.isObject()) {
                    throw fail(line, name + " colors in schema v"
                            + schemaVersion + " recording");
                }
                var colorFields = colors.fields();
                while (colorFields.hasNext()) {
                    var entry = colorFields.next();
                    if (!Set.of("body", "gun", "radar", "bullet", "scan")
                            .contains(entry.getKey())
                            || !entry.getValue().isTextual()
                            || !entry.getValue().asText()
                                    .matches("#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?")) {
                        throw fail(line, name + " invalid color "
                                + entry.getKey());
                    }
                }
            }
            boolean robotAlive = boolField(robot, "alive", line);
            if (robotAlive != alive.contains(name)) {
                throw fail(line, name + " alive=" + robotAlive
                        + " contradicts death events");
            }
            double x = number(robot, "x", line);
            double y = number(robot, "y", line);
            checkPosition(robot, line);
            double r = config.robotSize() / 2;
            if (robotAlive && !model.ramThisTurn
                    && (x < r - TOL
                            || x > config.battlefieldWidth() - r + TOL
                            || y < r - TOL
                            || y > config.battlefieldHeight() - r + TOL)) {
                throw fail(line, name + " position (" + x + ", " + y
                        + ") inside wall margin " + r);
            }
            if (turn == 0 && !model.ramThisTurn) {
                // Spawn margin is robotSize, minus one turn of
                // movement at acceleration-bound velocity (<= 1).
                double margin = config.robotSize() - 1;
                if (x < margin - TOL
                        || x > config.battlefieldWidth() - margin + TOL
                        || y < margin - TOL
                        || y > config.battlefieldHeight() - margin + TOL) {
                    throw fail(line, name + " spawn position (" + x
                            + ", " + y + ") outside spawn margin");
                }
            }
            if (model.wallThisTurn && !model.ramThisTurn) {
                double toWall = Math.min(
                        Math.min(Math.abs(x - r),
                                Math.abs(x - (config.battlefieldWidth()
                                        - r))),
                        Math.min(Math.abs(y - r),
                                Math.abs(y - (config.battlefieldHeight()
                                        - r))));
                if (toWall > 0.02) {
                    throw fail(line, name + " wall_hit but snapshot "
                            + "position (" + x + ", " + y
                            + ") is not on a wall");
                }
            }
            double heading = number(robot, "heading", line);
            double gunHeading = number(robot, "gunHeading", line);
            double radarHeading = number(robot, "radarHeading", line);
            checkHeading(heading, line, name);
            checkHeading(gunHeading, line, name);
            checkHeading(radarHeading, line, name);
            JsonNode prevRadar = robot.path("prevRadarHeading");
            if (!prevRadar.isMissingNode()) {
                if (!prevRadar.isNumber()) {
                    throw fail(line, name + " prevRadarHeading not "
                            + "a number");
                }
                checkHeading(prevRadar.asDouble(), line, name);
            }
            double velocity = number(robot, "velocity", line);
            if (Math.abs(velocity) > 8 + TOL) {
                throw fail(line, name + " velocity " + velocity
                        + " exceeds max 8");
            }
            boolean movedThisTurn = model.aliveAtTurnStart
                    && !"bullet".equals(model.diedCauseThisTurn);
            if (model.hasPrev) {
                double dx = x - model.prevX;
                double dy = y - model.prevY;
                double delta = Math.hypot(dx, dy);
                double maxDelta = 8 + (model.ramThisTurn
                        ? config.robotSize() / 2 : 0);
                if (!movedThisTurn) {
                    if (delta > TOL) {
                        throw fail(line, name + " moved " + delta
                                + " while dead");
                    }
                } else if (delta > maxDelta + TOL) {
                    throw fail(line, name + " position delta " + delta
                            + " exceeds " + maxDelta
                            + " (teleporting)");
                }
                if (!movedThisTurn) {
                    checkFrozen(name, "heading", heading,
                            model.prevHeading, line);
                    checkFrozen(name, "gunHeading", gunHeading,
                            model.prevGunHeading, line);
                    checkFrozen(name, "radarHeading", radarHeading,
                            model.prevRadarHeading, line);
                    if (Math.abs(velocity - model.prevVelocity) > TOL) {
                        throw fail(line, name + " velocity changed "
                                + "while dead");
                    }
                } else {
                    double headingDelta = Math.abs(
                            normalizeRelativeDeg(
                                    heading - model.prevHeading));
                    checkAngleDelta(name, "heading", heading,
                            model.prevHeading,
                            10 - 0.75 * Math.abs(model.prevVelocity),
                            line);
                    double gunDelta = Math.abs(normalizeRelativeDeg(
                            gunHeading - model.prevGunHeading));
                    checkAngleDelta(name, "gunHeading", gunHeading,
                            model.prevGunHeading, headingDelta + 20,
                            line);
                    checkAngleDelta(name, "radarHeading", radarHeading,
                            model.prevRadarHeading, gunDelta + 45, line);
                    if (model.wallThisTurn || model.ramThisTurn) {
                        if (Math.abs(velocity) > TOL) {
                            throw fail(line, name + " velocity "
                                    + velocity + " after wall/robot "
                                    + "hit, expected 0");
                        }
                    } else {
                        if (Math.abs(velocity - model.prevVelocity)
                                > 2 + TOL) {
                            throw fail(line, name + " velocity delta from "
                                    + model.prevVelocity + " to " + velocity
                                    + " exceeds 2");
                        }
                        if (Math.signum(velocity)
                                        == Math.signum(model.prevVelocity)
                                && Math.abs(velocity)
                                        > Math.abs(model.prevVelocity)
                                                + 1 + TOL) {
                            throw fail(line, name + " velocity magnitude "
                                    + "grew by more than acceleration 1");
                        }
                        // Displacement is the velocity step along
                        // the (new) heading (issue #156).
                        if (Math.abs(delta - Math.abs(velocity)) > 0.02) {
                            throw fail(line, name + " position delta "
                                    + delta + " does not match velocity "
                                    + velocity);
                        }
                        if (delta > 0.05) {
                            double moveHeading = Math.toDegrees(
                                    Math.atan2(dx, dy));
                            double expected = heading
                                    + (velocity < 0 ? 180 : 0);
                            if (Math.abs(normalizeRelativeDeg(
                                    moveHeading - expected)) > 1) {
                                throw fail(line, name + " moved at "
                                        + moveHeading + " degrees but "
                                        + "heading/velocity say "
                                        + expected);
                            }
                        }
                    }
                }
            } else if (Math.abs(velocity) > 1 + TOL) {
                throw fail(line, name + " velocity " + velocity
                        + " in turn 0 exceeds acceleration bound 1");
            }
            // Energy: exact carried model (drain already applied
            // above when due). Tolerance covers recording rounding
            // only; the model is not resynced to the snapshot.
            double energy = number(robot, "energy", line);
            if (energy < -TOL) {
                throw fail(line, name + " energy " + energy
                        + " is negative");
            }
            if (Math.abs(energy - model.energy) > 0.02) {
                throw fail(line, name + " energy " + energy
                        + " does not match modelled " + model.energy
                        + " (energy discontinuity)");
            }
            // Gun heat: shot heat or start heat, cooled unless the
            // robot died before the cooling phase.
            double heat = model.shotThisTurn
                    ? 1 + model.shotPower / 5 : model.heatStart;
            boolean cooled = model.diedCauseThisTurn == null
                    || "inactivity".equals(model.diedCauseThisTurn);
            if (cooled && model.aliveAtTurnStart) {
                heat = Math.max(0, heat - config.gunCoolingRate());
            }
            model.nextHeat = heat;
            double gunHeat = number(robot, "gunHeat", line);
            if (gunHeat < -TOL || Math.abs(gunHeat - heat) > TOL) {
                throw fail(line, name + " gunHeat " + gunHeat
                        + " does not match modelled " + heat);
            }
            Score score = scores.get(name);
            double recordedScore = number(robot, "score", line);
            // Recorded bullet damage is rounded to 4 decimals;
            // the recomputed total sums the rounded values while
            // the engine score is exact, so allow the same
            // per-hit rounding checkTruncated already allows.
            if (Math.abs(recordedScore - score.total())
                    > score.tolerance + 0.00005 * score.bulletHits) {
                throw fail(line, name + " recorded score "
                        + recordedScore + " does not match recomputed "
                        + score.total());
            }
        }

        private void checkSnapshotBullets(JsonNode event, long turn,
                                          long line)
                throws IOException {
            JsonNode bullets = event.path("bullets");
            if (!bullets.isArray()) {
                throw fail(line, "turn snapshot without bullets array");
            }
            Map<String, List<ShotState>> matched = new HashMap<>();
            for (JsonNode bullet : bullets) {
                checkKnownFields(bullet, Set.of("owner", "x", "y",
                        "prevX", "prevY", "heading", "power", "color"),
                        "snapshot bullet", line);
                // Engine stamps the shooter's bullet color (schema
                // v2 capture) on snapshot bullets; validate its
                // shape like paint colors instead of rejecting the
                // whole recording as unknown-field.
                checkPaintColor(bullet, line);
                String owner = text(bullet, "owner");
                requireParticipant(owner, line, "bullet");
                checkPosition(bullet, line);
                double heading = number(bullet, "heading", line);
                checkHeading(heading, line, "bullet");
                double power = checkPower(bullet, "power", line);
                double x = number(bullet, "x", line);
                double y = number(bullet, "y", line);
                // Trajectory continuity (issue #156): the snapshot
                // bullet must sit exactly where its tracked shot
                // has flown to, prevX/prevY one step behind.
                ShotState best = null;
                double bestError = Double.MAX_VALUE;
                for (ShotState shot : unmatchedShots
                        .getOrDefault(owner, List.of())) {
                    if (Math.abs(shot.power() - power) > EPS
                            || matched.getOrDefault(owner, List.of())
                                    .contains(shot)) {
                        continue;
                    }
                    double[] expected = shot.positionAfter(
                            turn - shot.turn() + 1);
                    double error = Math.hypot(expected[0] - x,
                            expected[1] - y);
                    if (error < bestError) {
                        bestError = error;
                        best = shot;
                    }
                }
                if (best == null || bestError > 0.05) {
                    throw fail(line, "snapshot bullet of " + owner
                            + " at (" + x + ", " + y + ") matches no "
                            + "tracked shot trajectory");
                }
                if (Math.abs(normalizeRelativeDeg(
                        heading - best.headingDeg())) > 0.01) {
                    throw fail(line, "snapshot bullet of " + owner
                            + " heading " + heading
                            + " does not match shot heading "
                            + best.headingDeg());
                }
                JsonNode prevX = bullet.path("prevX");
                JsonNode prevY = bullet.path("prevY");
                if (prevX.isNumber() && prevY.isNumber()) {
                    double[] expectedPrev = best.positionAfter(
                            turn - best.turn());
                    if (Math.hypot(expectedPrev[0] - prevX.asDouble(),
                            expectedPrev[1] - prevY.asDouble()) > 0.05) {
                        throw fail(line, "snapshot bullet of " + owner
                                + " prev position does not match "
                                + "trajectory");
                    }
                }
                matched.computeIfAbsent(owner, k -> new ArrayList<>())
                        .add(best);
            }
            for (String owner : expectedParticipants) {
                int live = unmatchedShots
                        .getOrDefault(owner, List.of()).size();
                int seen = matched.getOrDefault(owner, List.of()).size();
                if (live != seen) {
                    throw fail(line, "snapshot bullets of " + owner
                            + " do not reconcile: " + live
                            + " shots in flight, " + seen
                            + " in snapshot");
                }
            }
        }

        private void checkExplosions(JsonNode event, long line)
                throws IOException {
            JsonNode explosions = event.path("explosions");
            if (explosions.isMissingNode()) {
                return;
            }
            if (!explosions.isArray() || explosions.size() > 32) {
                throw fail(line, "explosions missing or over 32");
            }
            for (JsonNode explosion : explosions) {
                checkKnownFields(explosion, Set.of("owner", "x", "y",
                        "prevX", "prevY", "heading", "power",
                        "explosionTurnsLeft", "color"), "explosion", line);
                checkPaintColor(explosion, line);
                requireParticipant(text(explosion, "owner"), line,
                        "explosion");
                checkPosition(explosion, line);
                checkHeading(number(explosion, "heading", line), line,
                        "explosion");
                checkPower(explosion, "power", line);
                JsonNode left = explosion.path("explosionTurnsLeft");
                if (!left.isMissingNode()
                        && (!left.isIntegralNumber()
                                || left.asLong() < 1
                                || left.asLong()
                                        > config.bulletExplosionTurns())) {
                    throw fail(line, "explosionTurnsLeft "
                            + left.asText() + " outside [1, "
                            + config.bulletExplosionTurns() + "]");
                }
            }
        }

        private void roundEnded(JsonNode event, long line)
                throws IOException {
            requireInRound("round_ended", line);
            if (phase != -1 || !pendingBulletDeaths.isEmpty()
                    || !pendingRamDeaths.isEmpty()
                    || !fatalWallDeathDue.isEmpty()) {
                throw fail(line, "round_ended in the middle of turn "
                        + (lastTurn + 1) + " without its snapshot");
            }
            int round = intField(event, "round", line);
            if (round != currentRound) {
                throw fail(line, "round_ended for round " + round
                        + " while in round " + currentRound);
            }
            long turns = longField(event, "turns", line);
            if (turns != snapshotsThisRound) {
                throw fail(line, "round_ended turns " + turns
                        + " does not match snapshot count "
                        + snapshotsThisRound);
            }
            if (turns < 1) {
                throw fail(line, "round ended with no turns");
            }
            if (alive.size() > 1
                    && turns != config.maxTurnsPerRound()) {
                throw fail(line, "round ended with " + alive.size()
                        + " robots alive before maxTurnsPerRound");
            }
            String winner = nullableText(event, "winner", line);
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
            for (String name : alive) {
                scores.get(name).survival += 50;
            }
            if (winner != null) {
                scores.get(winner).survivalBonus +=
                        10.0 * (expectedParticipants.size() - 1);
                consecutiveDraws = 0;
                lastRoundDrawn = false;
            } else {
                consecutiveDraws++;
                lastRoundDrawn = true;
            }
            scorePlacements();
            roundsEnded++;
            inRound = false;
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
                while (i < dead.size()
                        && dead.get(i).getValue() == deathTurn) {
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

        private void matchKilled(JsonNode event, long line)
                throws IOException {
            if (!battleStarted || inRound || roundsEnded == 0
                    || roundsEnded != roundsStarted) {
                throw fail(line, "match_killed outside round end");
            }
            if (matchKilled) {
                throw fail(line, "second match_killed");
            }
            int round = intField(event, "round", line);
            long turn = longField(event, "turn", line);
            if (round != roundsStarted || turn != lastTurn) {
                throw fail(line, "match_killed for round " + round
                        + " turn " + turn + ", expected round "
                        + roundsStarted + " turn " + lastTurn);
            }
            if (!"inconclusive".equals(text(event, "reason"))) {
                throw fail(line, "match_killed with unknown reason "
                        + text(event, "reason"));
            }
            matchKilled = true;
        }

        private void battleEnded(JsonNode event, long line)
                throws IOException {
            if (!battleStarted) {
                throw fail(line, "battle_ended before battle_started");
            }
            if (inRound) {
                throw fail(line, "battle_ended inside round " + currentRound);
            }
            if (roundsEnded == 0 || roundsEnded != roundsStarted) {
                throw fail(line, "battle_ended before any round ended");
            }
            endReason = text(event, "endReason");
            if (!"completed".equals(endReason)
                    && !"inconclusive".equals(endReason)) {
                throw fail(line, "battle_ended with unknown endReason "
                        + endReason);
            }
            JsonNode results = event.path("results");
            if (!results.isArray()
                    || results.size() != expectedParticipants.size()) {
                throw fail(line, "battle_ended must carry one result "
                        + "per participant");
            }
            claimedResults = new ArrayList<>();
            for (int i = 0; i < results.size(); i++) {
                JsonNode result = results.get(i);
                checkKnownFields(result, Set.of("battleId", "robotName",
                        "score", "survival", "survivalBonus",
                        "bulletDamage", "ramDamageTimes2", "ramBonus",
                        "firsts", "seconds"), "battle_ended result",
                        line);
                String name = text(result, "robotName");
                if (!expectedParticipants.get(i).equals(name)) {
                    throw fail(line, "battle_ended result " + i + " is "
                            + name + ", expected participant "
                            + expectedParticipants.get(i));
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
                throw mismatch(name, "firsts", claimed.getFirsts(),
                        score.firsts);
            }
            if (claimed.getSeconds() != score.seconds) {
                throw mismatch(name, "seconds", claimed.getSeconds(),
                        score.seconds);
            }
            // Recorded numbers are rounded to 4 decimals; allow
            // that accumulation plus int truncation.
            double rounding = score.tolerance
                    + 0.00005 * score.bulletHits;
            checkTruncated(name, "bulletDamage", claimed.getBulletDamage(),
                    score.bulletDamage, rounding);
            checkTruncated(name, "ramDamageTimes2",
                    claimed.getRamDamageTimes2(), score.ramDamage,
                    rounding);
            checkTruncated(name, "ramBonus", claimed.getRamBonus(),
                    score.ramKillBonus, rounding);
            checkTruncated(name, "score", claimed.getScore(),
                    score.total(), rounding);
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
                                    double recomputed, double tolerance)
                throws IOException {
            // Claimed is the int truncation of the recomputed
            // value (up to recording rounding).
            if (claimed > recomputed + tolerance
                    || claimed <= recomputed - 1 - tolerance) {
                throw new IOException("recording result for " + name + ": "
                        + field + " claimed " + claimed
                        + " but recomputed from events as " + recomputed);
            }
        }

        private IOException mismatch(String name, String field,
                                     int claimed, double recomputed) {
            return new IOException("recording result for " + name + ": "
                    + field + " claimed " + claimed
                    + " but recomputed from events as " + recomputed);
        }

        private void addRoundDamage(String attacker, String victim,
                                    double amount) {
            roundDamage.computeIfAbsent(attacker, k -> new HashMap<>())
                    .merge(victim, amount, Double::sum);
        }

        /**
         * Consumes one tracked shot of {@code owner} (power match
         * unless {@code power < 0}) whose trajectory satisfies
         * {@code geometry}; fails when no shot matches at all
         * ("unmatched shot") or none satisfies the geometry.
         */
        private void consumeShot(String owner, double power, long line,
                                 String type,
                                 java.util.function.Predicate<ShotState>
                                         geometry,
                                 String geometryFailure)
                throws IOException {
            consumeShot(owner, power, line, type, geometry,
                    shot -> false, geometryFailure);
        }

        private void consumeShot(String owner, double power, long line,
                                 String type,
                                 java.util.function.Predicate<ShotState>
                                         geometry,
                                 java.util.function.Predicate<ShotState>
                                         preferred,
                                 String geometryFailure)
                throws IOException {
            List<ShotState> shots = unmatchedShots.get(owner);
            boolean anyPowerMatch = false;
            if (shots != null) {
                // Preferred candidates first (see bullet_hit
                // ambiguity), then any geometry match.
                for (int pass = 0; pass < 2; pass++) {
                    for (ShotState shot : shots) {
                        if (power >= 0
                                && Math.abs(shot.power() - power) > EPS) {
                            continue;
                        }
                        anyPowerMatch = true;
                        if (pass == 0 && !preferred.test(shot)) {
                            continue;
                        }
                        if (geometry.test(shot)) {
                            shots.remove(shot);
                            return;
                        }
                    }
                }
            }
            if (!anyPowerMatch) {
                throw fail(line, type + " by " + owner + " power " + power
                        + " has no unmatched shot");
            }
            throw fail(line, geometryFailure + " (" + type + " by "
                    + owner + ")");
        }

        /**
         * Like {@link #consumeShot} (any power), but when several
         * tracked shots satisfy {@code geometry} the one with the
         * highest {@code score} is consumed, not the first: the
         * event names only the shooter, so the best geometric
         * match is the bullet that actually produced it.
         */
        private void consumeShotBest(String owner, long line,
                                     String type,
                                     java.util.function.Predicate<ShotState>
                                             geometry,
                                     java.util.function.ToDoubleFunction<ShotState>
                                             score,
                                     String geometryFailure)
                throws IOException {
            List<ShotState> shots = unmatchedShots.get(owner);
            ShotState best = null;
            double bestScore = Double.NEGATIVE_INFINITY;
            if (shots != null) {
                for (ShotState shot : shots) {
                    if (geometry.test(shot)
                            && score.applyAsDouble(shot) > bestScore) {
                        best = shot;
                        bestScore = score.applyAsDouble(shot);
                    }
                }
            }
            if (best == null) {
                if (shots == null || shots.isEmpty()) {
                    throw fail(line, type + " by " + owner
                            + " has no unmatched shot");
                }
                throw fail(line, geometryFailure + " (" + type + " by "
                        + owner + ")");
            }
            shots.remove(best);
        }

        /** Segment vs axis-aligned box (engine bullet rule). */
        private static boolean segmentHitsBox(double px, double py,
                                              double qx, double qy,
                                              double cx, double cy,
                                              double half) {
            double dx = qx - px;
            double dy = qy - py;
            double t0 = 0.0;
            double t1 = 1.0;
            double[] p = {-dx, dx, -dy, dy};
            double[] q = {px - (cx - half), (cx + half) - px,
                    py - (cy - half), (cy + half) - py};
            for (int i = 0; i < 4; i++) {
                if (Math.abs(p[i]) < 1e-12) {
                    if (q[i] < 0) {
                        return false;
                    }
                } else {
                    double r = q[i] / p[i];
                    if (p[i] < 0) {
                        t0 = Math.max(t0, r);
                    } else {
                        t1 = Math.min(t1, r);
                    }
                    if (t0 > t1) {
                        return false;
                    }
                }
            }
            return true;
        }

        /**
         * The engine's segment test divides by a near-zero
         * determinant for (near-)collinear trajectories, so
         * head-on bullets on the same line destroy each other
         * even when their segments are far apart. Mirror that:
         * parallel headings on one line (within rounding) count.
         */
        private static boolean collinearTrajectories(ShotState a,
                                                     ShotState b,
                                                     double[] aFrom) {
            double diff = Math.abs(normalizeRelativeDeg(
                    a.headingDeg() - b.headingDeg()));
            if (Math.min(diff, Math.abs(diff - 180)) > 0.01) {
                return false;
            }
            double rad = Math.toRadians(b.headingDeg());
            double dx = Math.sin(rad);
            double dy = Math.cos(rad);
            double rx = aFrom[0] - b.x();
            double ry = aFrom[1] - b.y();
            return Math.abs(rx * dy - ry * dx) <= 0.05;
        }

        /** Segments cross or pass within rounding distance. */
        private static boolean segmentsNear(double[] a, double[] b,
                                            double[] c, double[] d) {
            return segmentsIntersect(a, b, c, d)
                    || Math.min(
                            Math.min(pointSegmentDistance(a, c, d),
                                    pointSegmentDistance(b, c, d)),
                            Math.min(pointSegmentDistance(c, a, b),
                                    pointSegmentDistance(d, a, b)))
                            <= 0.05;
        }

        private static double pointSegmentDistance(double[] p,
                                                   double[] a,
                                                   double[] b) {
            double dx = b[0] - a[0];
            double dy = b[1] - a[1];
            double lengthSq = dx * dx + dy * dy;
            double t = lengthSq == 0 ? 0
                    : Math.max(0, Math.min(1,
                            ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy)
                                    / lengthSq));
            return Math.hypot(p[0] - (a[0] + t * dx),
                    p[1] - (a[1] + t * dy));
        }

        /** Segment crossing test (engine bullet-bullet rule). */
        private static boolean segmentsIntersect(double[] a, double[] b,
                                                 double[] c, double[] d) {
            double d1x = b[0] - a[0];
            double d1y = b[1] - a[1];
            double d2x = d[0] - c[0];
            double d2y = d[1] - c[1];
            double denom = d1x * d2y - d1y * d2x;
            if (denom == 0.0) {
                return false;
            }
            double rx = c[0] - a[0];
            double ry = c[1] - a[1];
            double t = (rx * d2y - ry * d2x) / denom;
            double u = (rx * d1y - ry * d1x) / denom;
            double eps = 1e-9;
            return t >= -eps && t <= 1 + eps
                    && u >= -eps && u <= 1 + eps;
        }

        private void checkKnownFields(JsonNode node, Set<String> known,
                                      String what, long line)
                throws IOException {
            if (!node.isObject()) {
                throw fail(line, what + " is not a JSON object");
            }
            var fields = node.fields();
            while (fields.hasNext()) {
                String field = fields.next().getKey();
                if (!known.contains(field)) {
                    throw fail(line, what + " has unknown field "
                            + field);
                }
            }
        }

        /**
         * participantDetails, when present, must be internally
         * consistent with the bound participants (issue #156):
         * name is the participant (or its pre-suffix classname),
         * version is capped, displayName is name [+ version].
         */
        private void checkParticipantDetails(JsonNode event, long line)
                throws IOException {
            JsonNode details = event.path("participantDetails");
            if (details.isMissingNode()) {
                return;
            }
            if (!details.isArray()
                    || details.size() != expectedParticipants.size()) {
                throw fail(line, "participantDetails does not match "
                        + "participants");
            }
            for (int i = 0; i < details.size(); i++) {
                JsonNode detail = details.get(i);
                checkKnownFields(detail,
                        Set.of("identity", "name", "version", "displayName"),
                        "participantDetails", line);
                String participant = expectedParticipants.get(i);
                JsonNode identityNode = detail.path("identity");
                if (!identityNode.isMissingNode()
                        && !participant.equals(
                                identityNode.asText(null))) {
                    throw fail(line, "participantDetails identity "
                            + identityNode.asText(null)
                            + " does not match participant "
                            + participant);
                }
                String name = text(detail, "name");
                String suffix = "#" + (i + 1);
                String classname = participant.endsWith(suffix)
                        ? participant.substring(
                                0, participant.length() - suffix.length())
                        : participant;
                if (!classname.equals(name)) {
                    throw fail(line, "participantDetails name " + name
                            + " does not match participant "
                            + participant);
                }
                JsonNode versionNode = detail.path("version");
                String version = null;
                if (!versionNode.isMissingNode()
                        && !versionNode.isNull()) {
                    if (!versionNode.isTextual()
                            || versionNode.asText().length() > 64) {
                        throw fail(line, "participantDetails version "
                                + "over 64 chars for " + participant);
                    }
                    version = versionNode.asText();
                }
                String expectedDisplay = version == null
                        ? name : name + " " + version;
                if (!expectedDisplay.equals(
                        text(detail, "displayName"))) {
                    throw fail(line, "participantDetails displayName "
                            + text(detail, "displayName")
                            + " does not match " + expectedDisplay);
                }
            }
        }

        private void requireInRound(String type, long line)
                throws IOException {
            if (!battleStarted) {
                throw fail(line, type + " before battle_started");
            }
            if (!inRound) {
                throw fail(line, type + " outside a round");
            }
        }

        /**
         * An event inside a turn: current round, the turn being
         * built (last snapshot + 1), engine phase order.
         */
        private long requireTurnEvent(JsonNode event, long line,
                                      String type, int eventPhase)
                throws IOException {
            requireInRound(type, line);
            int round = intField(event, "round", line);
            if (round != currentRound) {
                throw fail(line, type + " for round " + round
                        + " while in round " + currentRound);
            }
            if (roundShouldHaveEnded) {
                throw fail(line, type + " after the round should "
                        + "have ended");
            }
            long turn = longField(event, "turn", line);
            if (turn != lastTurn + 1) {
                throw fail(line, type + " turn " + turn
                        + " out of sequence (expected " + (lastTurn + 1)
                        + ")");
            }
            if (turn >= config.maxTurnsPerRound()) {
                throw fail(line, type + " turn " + turn + " reaches "
                        + "maxTurnsPerRound " + config.maxTurnsPerRound());
            }
            if (eventPhase < phase) {
                throw fail(line, type + " out of engine phase order "
                        + "in turn " + turn);
            }
            phase = eventPhase;
            return turn;
        }

        private void requireParticipant(String name, long line, String type)
                throws IOException {
            if (name == null || !expectedParticipants.contains(name)) {
                throw fail(line, type + " names non-participant " + name);
            }
        }

        private void checkPosition(JsonNode node, long line)
                throws IOException {
            double x = number(node, "x", line);
            double y = number(node, "y", line);
            // Ram separation can push a centre up to a robot
            // size past the wall (engine does not clamp it).
            double slack = config.robotSize();
            if (x < -slack - TOL
                    || x > config.battlefieldWidth() + slack + TOL
                    || y < -slack - TOL
                    || y > config.battlefieldHeight() + slack + TOL) {
                throw fail(line, "position (" + x + ", " + y
                        + ") outside arena " + config.battlefieldWidth()
                        + "x" + config.battlefieldHeight());
            }
        }

        private void checkHeading(double heading, long line, String who)
                throws IOException {
            if (heading < -TOL || heading > 360 + TOL) {
                throw fail(line, who + " heading " + heading
                        + " outside [0, 360]");
            }
        }

        private void checkAngleDelta(String name, String field,
                                     double value, double previous,
                                     double maxDelta, long line)
                throws IOException {
            double delta = Math.abs(value - previous) % 360;
            if (delta > 180) {
                delta = 360 - delta;
            }
            if (delta > maxDelta + TOL) {
                throw fail(line, name + " " + field + " delta " + delta
                        + " exceeds " + maxDelta);
            }
        }

        private void checkFrozen(String name, String field, double value,
                                 double previous, long line)
                throws IOException {
            double delta = Math.abs(value - previous) % 360;
            if (delta > 180) {
                delta = 360 - delta;
            }
            if (delta > TOL) {
                throw fail(line, name + " " + field + " changed "
                        + "while dead");
            }
        }

        private double checkPower(JsonNode node, String field, long line)
                throws IOException {
            double power = number(node, field, line);
            // Lower bound is 0, not the 0.1 minimum bullet power:
            // the engine caps a shot at the shooter's remaining
            // energy, so a nearly-dead robot fires power < 0.1
            // (recorded as 0.0 after rounding).
            if (power < -TOL || power > 3 + TOL) {
                throw fail(line, field + " " + power + " outside [0, 3]");
            }
            return power;
        }

        private void checkConfigInt(JsonNode recorded, String field,
                                    int expected, long line)
                throws IOException {
            int value = intField(recorded, field, line);
            if (value != expected) {
                throw fail(line, "recorded config " + field + "=" + value
                        + ", expected " + expected);
            }
        }

        private void checkConfigIntIfPresent(JsonNode recorded,
                                             String field, int expected,
                                             long line) throws IOException {
            if (!recorded.path(field).isMissingNode()) {
                checkConfigInt(recorded, field, expected, line);
            }
        }

        private void checkConfigLong(JsonNode recorded, String field,
                                     long expected, long line)
                throws IOException {
            long value = longField(recorded, field, line);
            if (value != expected) {
                throw fail(line, "recorded config " + field + "=" + value
                        + ", expected " + expected);
            }
        }

        private void checkConfigDouble(JsonNode recorded, String field,
                                       double expected, long line)
                throws IOException {
            double value = number(recorded, field, line);
            if (Math.abs(value - expected) > EPS) {
                throw fail(line, "recorded config " + field + "=" + value
                        + ", expected " + expected);
            }
        }

        private void checkConfigDoubleIfPresent(JsonNode recorded,
                                                String field,
                                                double expected, long line)
                throws IOException {
            if (!recorded.path(field).isMissingNode()) {
                checkConfigDouble(recorded, field, expected, line);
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

    private static String nullableText(JsonNode node, String field,
                                       long line) throws IOException {
        JsonNode value = node.path(field);
        if (value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new IOException("invalid recording line " + line
                    + ": field " + field + " is not a string or null");
        }
        return value.asText();
    }

    private static boolean boolField(JsonNode node, String field, long line)
            throws IOException {
        JsonNode value = node.path(field);
        if (!value.isBoolean()) {
            throw new IOException("invalid recording line " + line
                    + ": field " + field + " is not a boolean");
        }
        return value.asBoolean();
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
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new IOException("invalid recording line " + line
                    + ": field " + field
                    + " is not an integer in int range");
        }
        return value.asInt();
    }

    private static long longField(JsonNode node, String field, long line)
            throws IOException {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new IOException("invalid recording line " + line
                    + ": field " + field
                    + " is not an integer in long range");
        }
        return value.asLong();
    }
}
