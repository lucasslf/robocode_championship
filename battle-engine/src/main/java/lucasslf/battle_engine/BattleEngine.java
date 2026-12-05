package lucasslf.battle_engine;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import lucasslf.battle_engine.recording.RecordingWriter;
import robocode.AdvancedRobot;
import robocode.BattleEndedEvent;
import robocode.Bullet;
import robocode.BulletHitBulletEvent;
import robocode.BulletHitEvent;
import robocode.BulletMissedEvent;
import robocode.HitByBulletEvent;
import robocode.HitRobotEvent;
import robocode.HitWallEvent;
import robocode.RobotDeathEvent;
import robocode.RobotStatus;
import robocode.RoundEndedEvent;
import robocode.Rules;
import robocode.ScannedRobotEvent;
import robocode.SkippedTurnEvent;
import robocode.StatusEvent;
import robocode.WinEvent;
import robocode.DeathEvent;
import robocode.Droid;

/**
 * The lean battle engine: a fixed-timestep turn loop over a
 * {@link BattleConfig}, running robots in-process on their own
 * threads behind the {@code robocode.*} peer boundary.
 *
 * <h2>Turn order (per turn)</h2>
 * <ol>
 *   <li>Pending fires from {@code fire()}/{@code setFire()} are executed, in host order.</li>
 *   <li>Bullets move; bullet-robot and bullet-wall collisions — before robots move (turn-order slice): the old engine updates bullets first, so the robot hit test uses the robots' pre-move positions and a robot killed by a bullet this turn never moves this turn.</li>
 *   <li>Robots move: velocity, body/gun/radar turns, walls.</li>
 *   <li>Robot-robot collisions.</li>
 *   <li>Radar sweeps generate scan events.</li>
 *   <li>Gun heat cools; then the inactivity rule runs (slice 5):
 *       a robot inactive for more than {@code inactivityTime} turns
 *       drains 0.1 energy per turn until the drain kills the robots
 *       and the round ends (spec section 13 — no match kill).</li>
 *   <li>Status events queue; deaths resolve.</li>
 *   <li>The turn is recorded.</li>
 * </ol>
 *
 * <h2>Inactivity (slice 5, shared counter since the
 * remaining-divergences work)</h2>
 * ONE shared inactivity counter for the whole battle (spec section
 * 13): it advances by one every turn and resets to 0 whenever the
 * cumulative energy loss anywhere in the battle reaches 10 — firing
 * costs, bullet damage, ram damage and deaths (a death counts as
 * 10) all count; energy gains, wall damage and the drain itself do
 * not. Movement, turning and scanning do not count. Proven on the
 * old engine with probe robots (see
 * {@code reference-battles/probe/README.md}): a robot firing
 * power-1 shots every ~10 turns (never hitting anything) keeps a
 * quiet robot at 100 energy for 1768 turns, and repeated rams (~1
 * per 14 turns) keep both robots drain-free for 2549 turns. Once
 * the counter has exceeded {@code inactivityTime} (default 450)
 * every living robot loses 0.1 energy per turn until something
 * loses 10 energy somewhere (usually a death, which resets the
 * counter) or every robot is dead; the drain is the classic
 * Robocode rule, and a round with no activity ends only because
 * the drain eventually kills the robots — there is NO match kill
 * for inactivity (spec section 13 is explicit). The old code
 * killed the whole match on the first drain turn; that truncated
 * real-bot matches (mirror ladder: 6 of 11 pairings killed
 * mid-battle) and was removed in the real-bot-compat work. The
 * only match kill left is the inconclusive backstop:
 * {@code maxConsecutiveDraws} rounds in a row ending drawn (a
 * deliberate, config-gated backstop for battles that cannot
 * produce a winner — the original engine has no draw detection
 * either, so this is a known deviation kept on purpose; 0 disables
 * it). A killed battle scores as it stands (damage already banked
 * counts; the partial round scores no survival or firsts) and the
 * recording marks it with a {@code match_killed} event and an
 * {@code endReason} of {@code "inconclusive"} on {@code battle_ended}
 * ({@code "completed"} otherwise). Termination without an
 * inactivity kill is still guaranteed: the drain kills every robot
 * within 1000 turns of starting, so every round ends, and the
 * battle is capped at {@code config.rounds()} rounds.
 *
 * <h2>Determinism</h2>
 * Start positions/headings and bullet processing order come from
 * per-round, per-purpose {@link Random} streams derived by HMAC
 * from the config's secret master seed (see
 * {@link BattleConfig#roundRandom(int, String)}); there is no
 * battle-long RNG, so observing one round cannot reveal the seed
 * or predict later rounds. The turn gate (see {@link RobotHost})
 * makes the turn order independent of thread scheduling. Same
 * config + seed + robots = same battle (robots that use their own
 * randomness, e.g. {@code Math.random()} or
 * {@code Utils.getRandom()}, are outside the engine's control,
 * exactly as in Robocode).
 *
 * <h2>Physics (slices 2–4)</h2>
 * Standard Robocode formulas (see {@link Rules}), measured on the
 * real 1.9.3.9 engine with probe robots (see
 * {@code reference-battles/probe/README.md}): the smooth
 * deceleration profile ({@link MovementPhysics}), the body turn rate
 * computed from the velocity at the start of the turn, and the fixed
 * {@code robotSize/2} wall margin. Slice 4 adds the bullet model:
 * a bullet starts at the firing robot's centre (not the muzzle),
 * first moves on the turn after it is created, flies at
 * {@code 20 - 3*power} px/turn, and hits when its movement segment
 * passes through the target's axis-aligned 36x36 bounding box (the
 * same box the scan rule uses); opposing bullets destroy each other
 * only when their movement segments actually cross (slice 7: the
 * end-of-turn distance check is wrong — parallel or collinear
 * segments never intersect, even if they overlap); a robot-robot
 * collision cancels the ramming robot's move (it stays at its
 * pre-move position, its {@code ahead()} returns, both robots take
 * 0.6 damage and stop). The gun starts each round hot (3.0) and
 * cools 0.1/turn; a bullet hit adds {@code 3*power} energy to the
 * shooter with no 100 cap. Slice 5 adds the inactivity rule (see
 * "Inactivity and match kill" above).
 */
public final class BattleEngine {

    /** The turn lock: guards all shared battle state and the turn gate. */
    final Object lock = new Object();

    final UUID battleId;
    final BattleConfig config;
    final RecordingWriter recording;

    /** Current turn within the round, 0-based. */
    volatile long turn;
    /** Current round, 1-based. */
    volatile int round;
    /** False once the current round has ended. */
    volatile boolean roundActive;

    private final List<RobotHost> hosts = new ArrayList<>();
    private final List<BulletState> bullets = new ArrayList<>();
    /**
     * Reserves the real stdout/stderr for the engine while robot
     * code runs (issue #149); installed for the battle in
     * {@link #runBattle}, shared with {@link DemoBattle} in the
     * sandbox. Null outside a battle.
     */
    private RobotOutputGuard outputGuard;
    /**
     * This round's "bullets" stream (bullet processing shuffle),
     * re-derived from the secret master seed at each round start.
     * Placement uses its own per-round stream, local to runRound.
     */
    private Random bulletRandom;
    private int nextBulletId = 1;
    private int totalTurns;

    /**
     * Energy drained per turn from a robot inactive for more than
     * {@code inactivityTime} turns. Measured on the old engine
     * (slice 5 probes): a never-active robot's energy falls 100.0,
     * 99.9, 99.8, ... from turn 452. A rule constant, not config —
     * the threshold is the configurable part.
     */
    private static final double INACTIVITY_DRAIN = 0.1;

    /**
     * The shared inactivity counter (spec section 13): ONE counter
     * for the whole battle, not one per robot. It advances by one
     * every turn (step 7 of the turn loop) and resets to 0 whenever
     * the cumulative energy loss anywhere in the battle reaches 10
     * (see {@link #energyLossAccumulator}). Once it exceeds
     * {@code inactivityTime} (default 450 — so the drain starts
     * after 451 inactive turns), every living robot loses 0.1 energy
     * per turn. Proven on the old engine: a robot firing power-1
     * shots (never hitting anything) keeps a quiet robot at 100
     * energy for 1768 turns — the quiet robot never drains while the
     * shooter keeps firing — and the drain starts exactly 451 turns
     * after the shooter's last shot.
     */
    private long inactiveTurns;

    /**
     * Cumulative energy loss anywhere in the battle since the last
     * inactivity reset. Firing costs, bullet damage, ram damage and
     * deaths (a death counts as 10) all add to it; energy gains do
     * not count, and neither do wall damage or the drain itself.
     * Every 10 accumulated resets {@link #inactiveTurns} to 0, with
     * any excess carrying over.
     */
    private double energyLossAccumulator;

    /**
     * Records energy lost anywhere in the battle toward the
     * inactivity reset. Called for firing costs, bullet and ram
     * damage, and deaths (10) — never for wall damage or the drain
     * itself, and never for energy gains.
     */
    private void addEnergyLoss(double amount) {
        energyLossAccumulator += amount;
        while (energyLossAccumulator >= 10) {
            energyLossAccumulator -= 10;
            inactiveTurns = 0;
        }
    }

    /**
     * Why the match was killed early, or null: {@code "inconclusive"}
     * ({@code maxConsecutiveDraws} drawn rounds in a row). Set by
     * {@link #endRoundLocked}; read by the round loop, which stops
     * the battle. A killed round scores nothing (see runBattle).
     * (An earlier "inactive" kill on the first drain turn was
     * removed in the real-bot-compat work — spec section 13 has no
     * match kill for inactivity; the drain ends the round instead.)
     */
    private String matchKilledReason;
    /** Set before battle_ended is written: capture from zombie
     * robot threads after that would invalidate the recording
     * ("event after battle_ended"), so it is dropped (F9). */
    private volatile boolean battleEndedWritten;

    /** Consecutive rounds that ended drawn (no winner); reset on a decisive round. */
    private int consecutiveDraws;

    public BattleEngine(UUID battleId, BattleConfig config, RecordingWriter recording) {
        this.battleId = battleId;
        this.config = config;
        this.recording = recording;
    }

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /**
     * Runs a full battle and returns one {@link BattleResult} per
     * robot, in spec order. The recording is written as the battle
     * runs. If the match is killed early (inconclusive draws), the
     * remaining rounds are skipped and the results are the scores
     * as they stand: damage already banked counts, the partial round
     * scores no survival points and no firsts. Inactivity never
     * kills the match: the drain ends the round (drawn, or with a
     * winner if one robot dies first) and the battle plays on.
     */
    public List<BattleResult> runBattle(List<RobotSpec> specs) throws IOException {
        // Reserve the real stdout/stderr before any robot code
        // runs: robot prints route to its console capture, so a
        // fake BattleResult line, a closed System.out, or an
        // output flood cannot garble the supervisor's result
        // channel into a double forfeit (issue #149).
        outputGuard = RobotOutputGuard.install(false);
        try {
            loadRobots(specs);
            writeBattleStarted();
            consecutiveDraws = 0;
            matchKilledReason = null;
            for (int r = 1; r <= config.rounds(); r++) {
                runRound(r);
                if (matchKilledReason != null) {
                    break;
                }
            }
            List<BattleResult> results = finishBattle();
            battleEndedWritten = true;
            writeBattleEnded(results);
            return results;
        } finally {
            for (RobotHost host : hosts) {
                outputGuard.unregister(host);
            }
            outputGuard.close();
            outputGuard = null;
        }
    }

    // ------------------------------------------------------------------
    // Setup
    // ------------------------------------------------------------------

    private void loadRobots(List<RobotSpec> specs) throws IOException {
        List<_RobotHostEntry> entries = new ArrayList<>();
        for (int i = 0; i < specs.size(); i++) {
            RobotSpec spec = specs.get(i);
            int index = i;
            _RobotHostEntry entry;
            long loadCpuStart = RobotHost.currentThreadCpuNanos();
            try {
                // Static initializers + constructor run on this
                // engine thread: the robot context routes their
                // output away from the real streams and, in the
                // sandbox, brackets them with context markers so a
                // hang/OOM/crash here attributes to this robot
                // alone, mirror pairings included (issue #149).
                entry = outputGuard.inRobotContext(index, "load", () -> {
                    if (spec.jar != null) {
                        RobotLoader.LoadedRobot loaded =
                                RobotLoader.load(spec.jar);
                        return new _RobotHostEntry(loaded.name(),
                                loaded.version(), loaded.robot(),
                                loaded.robot().getClass(), 0);
                    } else if (spec.robotClass != null) {
                        try {
                            return new _RobotHostEntry(spec.name, null,
                                    spec.robotClass.getDeclaredConstructor()
                                            .newInstance(),
                                    spec.robotClass, 0);
                        } catch (ReflectiveOperationException e) {
                            throw new IOException(
                                    "cannot instantiate robot "
                                            + spec.robotClass.getName(), e);
                        }
                    } else {
                        return new _RobotHostEntry(spec.name, null,
                                spec.instance, null, 0);
                    }
                });
            } catch (RobotFaultException e) {
                throw e;
            } catch (Exception | Error e) {
                // Any load failure — unloadable jar, static-init
                // Error, constructor throwing — is this robot's
                // fault, named by index so a mirror pairing (same
                // classname both sides) still attributes correctly.
                throw new RobotFaultException(index, "instantiate",
                        "cannot instantiate robot " + specLabel(spec)
                                + ": " + e, e);
            }
            long loadCpuEnd = RobotHost.currentThreadCpuNanos();
            long loadCpuNanos = loadCpuStart < 0 || loadCpuEnd < 0
                    ? 0 : Math.max(0, loadCpuEnd - loadCpuStart);
            entries.add(new _RobotHostEntry(entry.name(), entry.version(),
                    entry.robot(), entry.robotClass(), loadCpuNanos));
        }
        for (int i = 0; i < entries.size(); i++) {
            _RobotHostEntry entry = entries.get(i);
            // Unique identity per participant: class name, suffixed
            // with #<index+1> only when another participant shares
            // it. The supervisor derives expected recording
            // participants with the same rule (issue #87).
            String identity = entry.name();
            for (int j = 0; j < entries.size(); j++) {
                if (j != i && entries.get(j).name().equals(entry.name())) {
                    identity = entry.name() + "#" + (i + 1);
                    break;
                }
            }
            RobotHost host = new RobotHost(this, entry.robot(), entry.name(),
                    entry.version(), entry.robotClass(), i, identity);
            // Static-init/constructor CPU on this engine thread is
            // charged to the robot's first phase (issue #156).
            host.addCpuDebt(entry.loadCpuNanos());
            host.robot.setPeer(host);
            host.robot.setOut(host.consoleOut());
            hosts.add(host);
            outputGuard.register(host);
        }
        if (hosts.size() < 1) {
            throw new IllegalArgumentException("a battle needs at least 1 robot");
        }
    }

    private record _RobotHostEntry(String name, String version, robocode._RobotBase robot,
                                   Class<? extends robocode._RobotBase> robotClass,
                                   long loadCpuNanos) {
    }

    /** Best available label for a spec that failed to load. */
    private static String specLabel(RobotSpec spec) {
        if (spec.name != null) {
            return spec.name;
        }
        return spec.jar != null ? String.valueOf(spec.jar) : "?";
    }

    // ------------------------------------------------------------------
    // Rounds
    // ------------------------------------------------------------------

    private void runRound(int roundNum) throws IOException {
        round = roundNum;
        turn = 0;
        inactiveTurns = 0;
        energyLossAccumulator = 0;
        roundActive = true;
        bullets.clear();
        // Fresh per-round, per-purpose streams from the secret
        // master seed (HMAC sub-seeds): placement draws cannot
        // reveal or perturb the bullet shuffle, and neither stream
        // carries into the next round.
        Random placementRandom = config.roundRandom(roundNum, "placement");
        bulletRandom = config.roundRandom(roundNum, "bullets");
        for (RobotHost host : hosts) {
            host.score.resetRound();
            resetRobot(host, placementRandom);
        }
        // Round-start status notice at clock 0, delivered before
        // run() is invoked (probe on the original engine: first
        // onStatus has clock=evTime=statusTime=0 and runs before
        // the run() body; spec section 14). Bots that set up in
        // their first onStatus (Test0 registers its custom events
        // there) therefore have their commands apply from turn 1.
        // Ours previously delivered the first status at clock 1,
        // after an idle simulated turn.
        for (RobotHost host : hosts) {
            host.queueEvent(new StatusEvent(buildRobotStatus(host)));
        }
        writeRoundStarted();
        for (RobotHost host : hosts) {
            host.startRound();
        }

        while (roundActive) {
            synchronized (lock) {
                waitForAllParkedLocked();
                if (!roundActive) {
                    break;
                }
                applyTurnLocked();
                if (matchKilledReason != null) {
                    // Killed (inconclusive backstop, set by
                    // endRoundLocked): the partial round scores
                    // nothing — no survival, no firsts, no
                    // round_ended event. The match_killed event
                    // carries the reason; battle_ended repeats it.
                    // No mid-round kill exists anymore: inactivity
                    // ends the round via the drain, it never kills
                    // the match (spec section 13).
                    recordMatchKilledLocked();
                    roundActive = false;
                } else if (aliveCount() <= 1 || turn >= config.maxTurnsPerRound()) {
                    endRoundLocked();
                }
            }
        }
        for (RobotHost host : hosts) {
            host.joinRound();
        }
        // After end-handler dispatch (F9): values set in
        // onRoundEnded/onWin/onDeath — where learning bots save
        // state — are in the snapshot, and console printed there
        // is flushed before the next round / battle_ended.
        for (RobotHost host : hosts) {
            host.flushConsole();
            recordDebugProperties(host);
        }
    }

    /**
     * True while {@link #applyTurnLocked} is simulating a turn. Events
     * queued during the simulation carry the clock the robot will
     * observe when they are dispatched (see {@link #eventTime()}).
     */
    private boolean inTurnSimulation;

    /**
     * The clock value an event queued right now should carry. The
     * original engine advances the clock first and then simulates the
     * turn, so an event generated during a turn carries that turn's
     * number — the clock the handler observes at dispatch. Our
     * {@code turn} is the 0-based label of the turn being simulated
     * and is incremented only after the simulation, so an event
     * generated during the simulation carries {@code turn + 1} (the
     * original's turn number), while an event queued between turns
     * (round/battle end) carries the current clock {@code turn}, which
     * already counts the turns simulated. Before this, every event
     * carried {@code turn} and handlers saw getTime() = event time + 1
     * (proven by probe: 127/127 scans and 25/25 hits on this engine,
     * 0 mismatches on the old engine).
     */
    long eventTime() {
        return inTurnSimulation ? turn + 1 : turn;
    }
    private void resetRobot(RobotHost host, Random placementRandom)
            throws IOException {
        // Fresh instance per round for jar/class robots (the old
        // engine re-instantiates per round); instance robots are
        // reused. Must run before startRound spawns the thread.
        // The constructor runs robot code on this engine thread:
        // bracket it with the robot context (output routing +
        // sandbox context markers) and attribute a failure to
        // this host alone — a per-round re-instantiation failure
        // previously matched no attribution pattern and double-
        // forfeited both robots (issue #149).
        long resetCpuStart = RobotHost.currentThreadCpuNanos();
        try {
            outputGuard.inRobotContext(host.index, "reset", () -> {
                host.resetRobotForRound();
                return null;
            });
            long resetCpuEnd = RobotHost.currentThreadCpuNanos();
            if (resetCpuStart >= 0 && resetCpuEnd >= 0) {
                host.addCpuDebt(Math.max(0,
                        resetCpuEnd - resetCpuStart));
            }
        } catch (Exception | Error e) {
            throw new RobotFaultException(host.index, "reinstantiate",
                    "cannot re-instantiate robot " + host.identity
                            + ": " + e, e);
        }
        double margin = config.robotSize();
        double x = margin + placementRandom.nextDouble() * (config.battlefieldWidth() - 2 * margin);
        double y = margin + placementRandom.nextDouble() * (config.battlefieldHeight() - 2 * margin);
        double heading = placementRandom.nextDouble() * 2 * Math.PI;
        host.state.reset(x, y, heading, config.initialEnergy(), config.initialGunHeat());
        host.state.prevRadarHeading = heading;
        host.dead = false;
        host.done = false;
        host.skippedThisTurn = false;
        host.deathTurn = -1;
        host.lastDamager = null;
        host.lastDamageKind = null;
    }

    /**
     * Waits until every live, non-done robot is parked for this
     * turn or has exhausted its per-robot CPU budget (pass 3).
     * Each host is charged its own thread CPU time against
     * {@code maxTurnWaitMillis} (100x that on turn 0 and 10x on
     * turns 1-9 of a round: class loading/JIT/static init for a fresh robot
     * instance regularly exceeds the old engine's calibrated 10x
     * slice on a contended host, and the resulting skipped-turn
     * notices dispatched before the first scan crash real bots —
     * BeepBoop NPE'd in round 1 of every live battle), so a
     * heavy opponent cannot starve a light robot the way the
     * earlier shared wall-clock deadline did: a starved robot
     * consumes little CPU, so the engine keeps waiting for it to
     * park. A sleeping/blocked robot is skipped at the budget
     * pace (sleep counts against the old slice too), and
     * {@code maxTurnWallMillis} bounds how long a
     * runnable-but-starved robot can hold the turn, so a hung
     * robot cannot stall the battle. Skipped turns are paced at
     * the budget: a robot busy for 12 ms against a 6 ms budget
     * skips 2 turns over 12 ms of wall time, not hundreds of
     * turns in a burst. Caller holds the lock; waiting releases it.
     */
    /**
     * Early-round CPU budget multiplier (issue #156): 100x on
     * turn 0 (class loading/JIT/static init — BeepBoop rationale
     * below), 10x on turns 1-9, 1x after. The old flat 100x for
     * ten turns sanctioned ~6 s of precomputation per round.
     */
    static long earlyCpuMultiplier(long turn) {
        if (turn <= 0) {
            return 100L;
        }
        return turn < 10 ? 10L : 1L;
    }

    private void waitForAllParkedLocked() {
        for (RobotHost host : hosts) {
            if (host.state.alive && !host.done) {
                host.beginCpuPhase();
            }
        }
        long phaseWallStart = System.nanoTime();
        while (true) {
            if (!roundActive) {
                return;
            }
            long wallMillis = (System.nanoTime() - phaseWallStart) / 1_000_000L;
            boolean allReady = true;
            for (RobotHost host : hosts) {
                if (!host.state.alive || host.done) {
                    host.clearCpuPhase();
                    continue;
                }
                if (host.parkedForCurrentTurn()) {
                    // Parked main thread, but spawned threads in
                    // the robot's group may still be burning CPU:
                    // that compute is charged to this robot, so
                    // the turn is paced/skipped exactly as if the
                    // main thread were busy (issue #87). An idle
                    // spawned thread costs nothing.
                    long parkedBudgetMillis = config.maxTurnWaitMillis()
                            * earlyCpuMultiplier(host.cpuPhaseStartTurn);
                    if (host.cpuBudgetExceeded(parkedBudgetMillis * 1_000_000L)) {
                        long paceMillis = Math.min(parkedBudgetMillis,
                                config.maxTurnWallMillis()
                                        * (host.cpuPhaseStartTurn < 10 ? 10L : 1L));
                        if (wallMillis < paceMillis) {
                            allReady = false;
                            break;
                        }
                        host.parkedOverBudget = true;
                        continue;
                    }
                    if (host.hasBurningSpawnedThread()
                            && wallMillis < config.maxTurnWallMillis()
                                    * (host.cpuPhaseStartTurn < 10 ? 10L : 1L)) {
                        allReady = false;
                        break;
                    }
                    host.clearCpuPhase();
                    continue;
                }
                long budgetMillis = config.maxTurnWaitMillis()
                        * earlyCpuMultiplier(host.cpuPhaseStartTurn);
                boolean overCpu = host.cpuBudgetExceeded(budgetMillis * 1_000_000L);
                Thread.State threadState = host.threadState();
                // BLOCKED is excluded: a light robot blocked on the
                // engine lock behind another robot's API call is
                // starved, not sleeping, and must not be skipped.
                boolean sleepingOrBlocked = threadState == Thread.State.TIMED_WAITING
                        || threadState == Thread.State.WAITING;
                long wallLimitMillis = config.maxTurnWallMillis()
                        * (host.cpuPhaseStartTurn < 10 ? 10L : 1L);
                boolean over = overCpu
                        || wallMillis >= wallLimitMillis
                        || (sleepingOrBlocked && wallMillis >= budgetMillis);
                if (!over) {
                    allReady = false;
                    break;
                }
                // Pace skipped turns at the budget (capped by the
                // wall safety bound): do not advance faster than
                // one budget of wall time per skipped turn.
                long paceMillis = Math.min(budgetMillis, wallLimitMillis);
                if (wallMillis < paceMillis) {
                    allReady = false;
                    break;
                }
            }
            if (allReady) {
                for (RobotHost host : hosts) {
                    host.skippedThisTurn = host.state.alive && !host.done
                            && (!host.parked || host.parkedOverBudget);
                    if (host.parkedOverBudget) {
                        // Fresh phase next turn: this skipped turn
                        // pays one budget of the overrun; any excess
                        // (e.g. a multi-budget constructor) stays as
                        // debt against the next phase (issue #156).
                        host.parkedOverBudget = false;
                        host.settleCpuPhase(config.maxTurnWaitMillis()
                                * earlyCpuMultiplier(
                                        host.cpuPhaseStartTurn)
                                * 1_000_000L);
                    }
                    if (host.skippedThisTurn) {
                        // A parked host is waiting for the engine to
                        // advance, even if it parked for an earlier
                        // turn while a heavy opponent overran: that
                        // is not a skipped turn for the parked robot.
                        // The turn being skipped is the one about to
                        // be simulated (label turn, original number
                        // turn + 1): stamp the event with that number
                        // so it matches the clock at dispatch.
                        host.clearPendingEventsForSkippedTurn();
                        host.queueEventAt(new SkippedTurnEvent(turn + 1), turn + 1);
                        recordSkippedTurn(host);
                    }
                }
                return;
            }
            try {
                // Poll: CPU-budget expiry produces no notify.
                lock.wait(0, 500_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** One turn of physics, events and recording. Caller holds the lock. */
    private void applyTurnLocked() {
        inTurnSimulation = true;
        // 1. Pending fires (fire() and setFire()), in host order.
        // Queued by the robot threads, created here — never by the
        // robots themselves — so shot order is deterministic. The
        // old engine loads queued commands and creates bullets
        // before bullets update and robots move (spec section 2;
        // probe: the bullet has moved one step by the time the
        // firing robot's execute() returns). The bullet's heading
        // is the gun heading at call time, stored on the pending
        // fire (probe-proven 2026-12-02: a gun turn queued before
        // setFireBullet does not change the bullet's heading), and
        // its origin is the robot's pre-move centre.
        for (RobotHost host : hosts) {
            if (!host.state.alive) {
                host.state.pendingFires.clear();
                continue;
            }
            for (RobotState.PendingFire pending : host.state.pendingFires) {
                double heading = pending.heading() != null
                        ? pending.heading() : host.state.gunHeading;
                fireBullet(host, pending.power(), heading, pending.bullet());
            }
            host.state.pendingFires.clear();
        }
        // 2. Bullets — before robots move (turn-order slice): the
        // old engine updates bullets first, so the robot hit test
        // uses the robots' pre-move positions, a robot killed by a
        // bullet this turn never moves this turn, and a robot that
        // moves into a bullet's path this turn is not hit until the
        // bullet moves again next turn. moveBullets() itself is
        // unchanged (slice 7: shuffled per-bullet processing, wall
        // -> robot -> bullet checks, segment crossing).
        moveBullets();
        // 3. Movement.
        for (RobotHost host : hosts) {
            if (host.state.alive) {
                updateMovement(host);
            }
        }
        // 4. Robot-robot collisions.
        checkRobotCollisions();
        // 5. Radar.
        doRadarScans();
        // 6. Gun cooling.
        for (RobotHost host : hosts) {
            if (host.state.alive) {
                host.state.gunHeat = Math.max(0, host.state.gunHeat - config.gunCoolingRate());
            }
        }
        // 6b. Inactivity (spec section 13): drain, and kill the
        // match if every robot still alive is draining. Runs before
        // the status events and the turn record, so both show the
        // drained energy. The shared counter advances after this
        // step (step 7 of the turn loop), so the drain uses the
        // count as of the previous turn.
        applyInactivityLocked();
        inactiveTurns++;
        // 7. Junior robots sync their public fields.
        for (RobotHost host : hosts) {
            host.syncJuniorRobot();
        }
        // 8. Status events.
        for (RobotHost host : hosts) {
            if (host.state.alive) {
                host.queueEvent(new StatusEvent(buildRobotStatus(host)));
            }
        }
        // 9. Record the turn.
        recordTurn();
        // All of this turn's events are queued; clear the flag before
        // the clock advances so round/battle-end events queued after
        // it carry the current clock (see eventTime()).
        inTurnSimulation = false;
        totalTurns++;
        turn++;
        // Wake the parked robots: they dispatch their events, run
        // their code and park again for the new turn. (The engine
        // holds the lock here, so they only proceed once it waits
        // for the next turn — no missed wakeups.)
        lock.notifyAll();
    }

    /**
     * Inactivity rule (spec section 13), run once per turn after gun
     * cooling. ONE shared counter for the whole battle: once it
     * exceeds {@code inactivityTime} every living robot loses
     * {@link #INACTIVITY_DRAIN} energy. There is NO match kill here
     * (spec section 13: "no match kill, no draw detection, and no
     * maximum round length in the original engine: a round with no
     * activity ends only because the drain eventually kills the
     * robots"). The drain runs until the robots die — the round then
     * ends normally (drawn if both die on the same turn, or with a
     * winner if the low-energy robot dies first) and the battle
     * plays its remaining rounds. The old code killed the whole
     * match on the first drain turn; that truncated real-bot matches
     * (mirror ladder: 6 of 11 pairings killed mid-battle, e.g.
     * DrussGT vs Wiggins killed in round 13 of 50) and is removed.
     * Termination does not need the kill: the drain kills every
     * robot within 1000 turns of starting (0.1/turn from 100
     * energy), so every round ends, and the battle is capped at
     * {@code config.rounds()} rounds. The only match kill left is
     * the inconclusive backstop ({@code maxConsecutiveDraws} drawn
     * rounds in a row, set in {@link #endRoundLocked}).
     * The counter itself advances after this step (step 7 of the
     * turn loop), so the drain uses the count as of the previous
     * turn — the drain starts on turn {@code inactivityTime + 1},
     * after that many inactive turns. The drain does not feed the
     * accumulator and does not reset the counter, so once it starts
     * it continues until something loses 10 energy somewhere
     * (usually a death, which resets it).
     */
    private void applyInactivityLocked() {
        if (inactiveTurns > config.inactivityTime()) {
            for (RobotHost host : hosts) {
                if (host.state.alive) {
                    damageRobot(host, INACTIVITY_DRAIN, null, "inactivity");
                }
            }
        }
    }

    /** End-of-round scoring and events. Caller holds the lock. */
    private void endRoundLocked() {
        roundActive = false;
        List<RobotHost> alive = aliveHosts();
        RobotHost winner = alive.size() == 1 ? alive.get(0) : null;
        for (RobotHost host : hosts) {
            if (host.state.alive) {
                host.score.scoreSurvival();
            }
        }
        if (winner != null) {
            winner.score.scoreLastSurvivor(hosts.size());
            winner.queueEvent(new WinEvent());
            consecutiveDraws = 0;
        } else {
            // A drawn round: no winner. Enough of these in
            // a row and the battle is inconclusive — kill the match
            // (slice 5), unless this was already the last round.
            consecutiveDraws++;
            if (config.maxConsecutiveDraws() > 0
                    && consecutiveDraws >= config.maxConsecutiveDraws()
                    && round < config.rounds()) {
                matchKilledReason = "inconclusive";
            }
        }
        scorePlacementsLocked(alive);
        // Round-ended goes to every robot, dead or alive: learning
        // bots save state there, and a robot that died this round
        // still gets the call on the old engine (probe-proven
        // 2026-12-02; ours previously queued it only for survivors,
        // so a dying bot never saved).
        for (RobotHost host : hosts) {
            host.queueEvent(new RoundEndedEvent(round, (int) turn, totalTurns));
        }
        if (round >= config.rounds() || matchKilledReason != null) {
            // Battle-ended must reach robot threads in the final
            // round's batch (old order: RoundEnded, Win,
            // BattleEnded, RobotDeath — probe-proven 2026-12-02).
            // Queueing it in finishBattle was too late: threads
            // had already joined, so onBattleEnded never ran and
            // learning bots never saved at battle end.
            List<RobotHost> ranked = new ArrayList<>(hosts);
            ranked.sort(Comparator.comparingDouble((RobotHost h) -> h.score.totalScore()).reversed());
            for (int i = 0; i < ranked.size(); i++) {
                RobotHost host = ranked.get(i);
                host.queueEvent(new BattleEndedEvent(matchKilledReason != null,
                        host.score.toBattleResults(host.identity, i + 1)));
            }
        }
        recordRoundEnded(winner == null ? null : winner.identity);
        if (matchKilledReason != null) {
            recordMatchKilledLocked();
        }
        lock.notifyAll();
    }

    /**
     * Placement scoring (firsts/seconds/thirds), deferred to round
     * end so simultaneous deaths share a placement: on the old
     * engine two robots dying on the same turn both get a first
     * and neither gets survival or the last-survivor bonus
     * (probe-proven 2026-12-02: idle pair, 49 drawn rounds, both
     * firsts=49). Robots alive at a capped round end share first.
     * Dead robots rank by death turn, latest death best.
     */
    private void scorePlacementsLocked(List<RobotHost> alive) {
        int rank = 1;
        if (!alive.isEmpty()) {
            for (RobotHost host : alive) {
                host.score.scoreFirst();
            }
            rank = 2;
        }
        List<RobotHost> dead = new ArrayList<>();
        for (RobotHost host : hosts) {
            if (!host.state.alive) {
                dead.add(host);
            }
        }
        dead.sort(Comparator.comparingLong((RobotHost h) -> h.deathTurn).reversed());
        int i = 0;
        while (i < dead.size() && rank <= 3) {
            long deathTurn = dead.get(i).deathTurn;
            while (i < dead.size() && dead.get(i).deathTurn == deathTurn) {
                if (rank == 1) {
                    dead.get(i).score.scoreFirst();
                } else if (rank == 2) {
                    dead.get(i).score.scoreSecond();
                } else {
                    dead.get(i).score.scoreThird();
                }
                i++;
            }
            rank++;
        }
    }

    private List<BattleResult> finishBattle() {
        List<RobotHost> ranked = new ArrayList<>(hosts);
        ranked.sort(Comparator.comparingDouble((RobotHost h) -> h.score.totalScore()).reversed());
        List<BattleResult> results = new ArrayList<>();
        for (int i = 0; i < ranked.size(); i++) {
            RobotHost host = ranked.get(i);
            results.add(host.score.toBattleResult(battleId, host.identity));
        }
        // Keep result order in spec order for the caller.
        results.sort(Comparator.comparingInt(r -> indexOfIdentity(r.robotName())));
        return results;
    }

    private int indexOfIdentity(String identity) {
        for (int i = 0; i < hosts.size(); i++) {
            if (hosts.get(i).identity.equals(identity)) {
                return i;
            }
        }
        return hosts.size();
    }

    // ------------------------------------------------------------------
    // Firing (caller holds the lock)
    // ------------------------------------------------------------------

    /**
     * Fires a bullet for {@code host} if the gun is cool and the
     * robot can afford it. Returns the bullet snapshot, or null.
     * Called only from {@link #applyTurnLocked} (host order).
     */
    Bullet fireBullet(RobotHost host, double power, double heading, Bullet robotBullet) {
        RobotState s = host.state;
        if (!s.alive) {
            return null;
        }
        if (s.gunHeat > 0 || s.energy < power) {
            if (robotBullet != null) {
                robotBullet.update(s.x, s.y, heading, null, false);
            }
            return null;
        }
        s.energy -= power;
        s.gunHeat = Rules.getGunHeat(power);
        // Firing costs energy, and energy lost anywhere feeds the
        // shared inactivity accumulator (spec section 13).
        addEnergyLoss(power);
        // Slice 4: the bullet starts at the firing robot's centre,
        // not at the muzzle. It is created at command load, before
        // this turn's bullet update, so it moves in the same turn
        // it is created (createdTurn is stamped one turn back so
        // moveBullets does not skip it). The heading is the gun
        // heading at call time (see applyTurnLocked step 1).
        BulletState bullet = new BulletState(nextBulletId++, host.identity, host.displayName, power,
                Rules.getBulletSpeed(power), s.x, s.y, heading, turn - 1);
        bullet.color = CapturingGraphics2D.colorJson(s.bulletColor);
        bullet.robotBullet = robotBullet;
        if (robotBullet != null) {
            robotBullet.update(s.x, s.y, heading, null, true);
        }
        bullets.add(bullet);
        recordShot(host, bullet);
        return robotBullet != null ? robotBullet : bullet.toBullet(null);
    }

    // ------------------------------------------------------------------
    // Movement (caller holds the lock)
    // ------------------------------------------------------------------

    private void updateMovement(RobotHost host) {
        RobotState s = host.state;
        // Skipped-turn remaining freeze (probe-proven 2026-12-02,
        // SkipRemainingProbe): on a turn the robot thread is
        // skipped, position/velocity/headings still advance, but
        // distance/body/gun/radar remaining do NOT decrement —
        // the last command set keeps executing, so turns and
        // moves overshoot their commanded totals until the robot
        // executes again. Remaining drops by one turn's worth on
        // the next non-skipped turn.
        boolean freezeRemaining = host.skippedThisTurn;
        s.prevRadarHeading = s.radarHeading;
        // Snapshot for the collision check (slice 4): a ramming
        // robot is restored to this position when its move is
        // cancelled by a collision.
        s.prevX = s.x;
        s.prevY = s.y;

        // The body turn rate for this turn uses the velocity at the
        // START of the turn, before this turn's velocity update
        // (measured on the old engine: a robot accelerating from rest
        // while turning turns 10 degrees on the first turn, and a
        // robot whose move completes still turns at the rate of its
        // last movement velocity that turn).
        double turnRateVelocity = s.velocity;

        // Velocity from the optimal-velocity profile: goal speed
        // for the remaining distance, velocity moved toward it
        // (MovementPhysics). A stopped robot coasts to a halt with
        // its remaining distance preserved, so resume() continues
        // the move. Over-drive: if the stopping distance exceeds
        // the remaining distance while moving toward the goal (or
        // standing still), the move is finished once velocity
        // reaches 0, whatever remaining distance is left.
        double remaining = s.stopped ? 0 : s.moveRemaining;
        if (!s.stopped && (remaining == 0 || s.velocity == 0
                || Math.signum(s.velocity) == Math.signum(remaining))
                && MovementPhysics.stoppingDistance(s.velocity) > Math.abs(remaining)) {
            s.overDrive = true;
        }
        s.velocity = MovementPhysics.nextVelocity(s.velocity, remaining, s.maxVelocity);

        // Body turn, limited by speed (and by setMaxTurnRate).
        double maxTurn = Rules.getTurnRateRadians(Math.abs(turnRateVelocity));
        if (s.maxTurnRateRadians > 0) {
            maxTurn = Math.min(maxTurn, s.maxTurnRateRadians);
        }
        double bodyTurn = clamp(s.bodyTurnRemaining, -maxTurn, maxTurn);
        s.heading = normalizeAngle(s.heading + bodyTurn);
        if (!freezeRemaining) {
            s.bodyTurnRemaining -= bodyTurn;
        }

        // Gun/radar turn math (probe-proven 2026-12-02, pass 4,
        // Adjust2Probe matrix): headings are always dragged by
        // their parents — gun delta = bodyTurn + gunMotor, radar
        // delta = gun delta + radarMotor. The adjust flags instead
        // subtract the parent turn from the remaining amount before
        // the motor clamp, so with adjust on, the remaining amount
        // is the desired ABSOLUTE rotation: a gun commanded +50
        // while the body turns +10 rotates +30 on the first turn
        // (10 body + 20 motor) and reports 20 remaining, while a
        // gun commanded 0 stays put (motor compensates -10).
        // Radar adjusts subtract bodyTurn and/or gunMotor according
        // to the two radar flags independently.
        double gunRemaining = s.gunTurnRemaining
                - (s.adjustGunForBodyTurn ? bodyTurn : 0);
        double gunTurn = clamp(gunRemaining, -Rules.GUN_TURN_RATE_RADIANS, Rules.GUN_TURN_RATE_RADIANS);
        double gunDelta = bodyTurn + gunTurn;
        s.gunHeading = normalizeAngle(s.gunHeading + gunDelta);
        if (!freezeRemaining) {
            s.gunTurnRemaining = gunRemaining - gunTurn;
        }

        double radarRemaining = s.radarTurnRemaining
                - (s.adjustRadarForBodyTurn ? bodyTurn : 0)
                - (s.adjustRadarForGunTurn ? gunTurn : 0);
        double radarTurn = clamp(radarRemaining, -Rules.RADAR_TURN_RATE_RADIANS, Rules.RADAR_TURN_RATE_RADIANS);
        double radarDelta = gunDelta + radarTurn;
        s.radarHeading = normalizeAngle(s.radarHeading + radarDelta);
        if (!freezeRemaining) {
            s.radarTurnRemaining = radarRemaining - radarTurn;
        }

        // Scan flag: the old engine scans when the robot moved or
        // turned at all this turn, even with a frozen radar
        // (probe-proven 2026-12-02, pass 3: scans every turn while
        // the gun turns). Cleared after the scan phase.
        s.movedOrTurned = s.velocity != 0 || bodyTurn != 0
                || gunDelta != 0 || radarDelta != 0;

        // Snap floating-point dust to zero: 360 degrees of gun turn
        // is 18 turns of pi/9, but in doubles the remainder can be
        // ~1e-15 instead of exactly 0, which made a blocking
        // turnGunRight(360) wait one extra turn before returning.
        // The old engine's turns complete on the exact turn.
        if (Math.abs(s.bodyTurnRemaining) < 1e-9) {
            s.bodyTurnRemaining = 0;
        }
        if (Math.abs(s.gunTurnRemaining) < 1e-9) {
            s.gunTurnRemaining = 0;
        }
        if (Math.abs(s.radarTurnRemaining) < 1e-9) {
            s.radarTurnRemaining = 0;
        }

        // Position: the robot moves by its full velocity, even if
        // that overshoots the remaining distance (over-drive) or
        // moves against it while reversing (probe-measured pass 4).
        double step = s.velocity;
        double newX = s.x + Math.sin(s.heading) * step;
        double newY = s.y + Math.cos(s.heading) * step;

        // Walls: the old engine does NOT clamp the step to the
        // arena — it shortens the step along the heading so the
        // robot stops ON the wall, on its original line of motion.
        // Probe-measured on the old engine (Dec 2026, DiagWall: a
        // robot driving at heading 45 deg at full speed into the
        // top wall stops at (unclampedX - overshoot, 582), not at
        // the pure clamp (unclampedX, 582) — the component parallel
        // to the wall is cut by exactly the overshoot, i.e. the step
        // ends where the movement segment crosses the wall). Only
        // the first violated edge is handled, in left/right/bottom/
        // top order (spec section 11); the final clamp catches the
        // other coordinate on a corner hit. The margin is a fixed
        // robotSize/2 regardless of heading (measured on the old
        // engine: a robot at heading 45 stops at the same 18 px
        // margin as heading 0).
        double r = config.robotSize() / 2;
        double minX = r, maxX = config.battlefieldWidth() - r;
        double minY = r, maxY = config.battlefieldHeight() - r;
        if (newX < minX || newX > maxX || newY < minY || newY > maxY) {
            // First violated edge: shorten the step along the
            // heading so the robot ends exactly on that wall.
            double wallX = newX, wallY = newY;
            double hitDx = 0, hitDy = 0;
            if (newX < minX) {
                double t = (minX - s.x) / (newX - s.x);
                wallX = minX;
                wallY = s.y + t * (newY - s.y);
                hitDx = -1;
            } else if (newX > maxX) {
                double t = (maxX - s.x) / (newX - s.x);
                wallX = maxX;
                wallY = s.y + t * (newY - s.y);
                hitDx = 1;
            } else if (newY < minY) {
                double t = (minY - s.y) / (newY - s.y);
                wallY = minY;
                wallX = s.x + t * (newX - s.x);
                hitDy = -1;
            } else { // newY > maxY
                double t = (maxY - s.y) / (newY - s.y);
                wallY = maxY;
                wallX = s.x + t * (newX - s.x);
                hitDy = 1;
            }
            double clampedX = clamp(wallX, minX, maxX);
            double clampedY = clamp(wallY, minY, maxY);
            double wallDamage = Rules.getWallHitDamage(Math.abs(s.velocity));
            double wallBearing = normalizeRelative(Math.atan2(hitDx, hitDy) - s.heading);
            s.x = clampedX;
            s.y = clampedY;
            s.velocity = 0;
            if (!freezeRemaining) {
                s.moveRemaining = 0;
                s.overDrive = false;
            }
            // The wall-hit notice fires on every wall contact,
            // whatever the damage (spec section 7; proven on the old
            // engine: an advanced robot crawling at |velocity| = 1
            // gets the notice with zero damage and no energy lost).
            // Wall damage is advanced-robots only (spec section 7;
            // proven: a basic robot driving into a wall at
            // |velocity| = 8 loses nothing, an advanced robot loses
            // max(|v| / 2 - 1, 0) = 3.0). The recording carries the
            // damage actually dealt, not the computed figure — a
            // basic robot's wall_hit line reads damage 0.
            host.queueEvent(new HitWallEvent(wallBearing));
            double dealt = (wallDamage > 0 && host.robot instanceof AdvancedRobot)
                    ? wallDamage : 0;
            recordWallHit(host, dealt);
            if (dealt > 0) {
                damageRobot(host, dealt, null, "wall");
            }
            return;
        }
        s.x = newX;
        s.y = newY;

        // Consume the remaining distance by the signed velocity
        // every turn — including while reversing, when it grows
        // past the commanded amount (probe-measured pass 4:
        // setAhead(-60) at velocity 3 leaves remaining -61, -60.5,
        // -59, ...). While stopped the remaining distance is
        // preserved. Over-drive finishes the move at velocity 0.
        if (!s.stopped && !freezeRemaining) {
            s.moveRemaining -= step;
            if (Math.abs(s.moveRemaining) < 1e-9) {
                s.moveRemaining = 0;
            }
            if (s.overDrive && s.velocity == 0) {
                s.moveRemaining = 0;
                s.overDrive = false;
            }
        }
    }

    // ------------------------------------------------------------------
    // Bullets (caller holds the lock)
    // ------------------------------------------------------------------

    /**
     * Bullets (slices 4 and 7). A bullet first moves on the turn
     * after it is created (it is created in the fires phase of its
     * creation turn and skipped here that turn — measured on the old
     * engine: a bullet fired on turn T is N * speed px from the
     * firing robot after N moves, with the first move on turn T+1).
     * It then flies at {@code 20 - 3*power} px/turn.
     *
     * <p>Slice 7 replaces the slice-4 end-of-turn distance check
     * with the old engine's actual rule (see the slice-7 spec in
     * reference-battles/slice7-bullet-bullet-spec.md): bullets are
     * processed one at a time in a shuffled order (from this round's
     * "bullets" HMAC sub-seed stream, so same config + seed stays
     * deterministic), and for each bullet, in order:
     * <ol>
     *   <li>it moves, recording its movement segment;</li>
     *   <li>wall check: its new position within
     *   {@code bulletWallMargin} of any arena edge destroys it as a
     *   wall hit;</li>
     *   <li>robot check: its movement segment passing through another
     *   robot's axis-aligned 36x36 box hits that robot (the same box
     *   the scan rule uses — the old engine's circle of radius 18 is
     *   wrong: a power-1 bullet hits while still 20.3 px from the
     *   target's centre, outside the circle but inside the box);</li>
     *   <li>bullet check: its movement segment actually crossing
     *   another flying bullet's most recent movement segment (the
     *   current turn's if that bullet was already processed, else the
     *   previous turn's) destroys both. Parallel or collinear
     *   segments never intersect, even if they overlap — which is why
     *   exactly head-on volleys (nearly) never collide and close
     *   approaches usually do not.</li>
     * </ol>
     * A bullet destroyed by any of these stays in its explosion
     * state for {@code bulletExplosionTurns} turns (it does not move
     * and cannot collide) and is then removed. A bullet-bullet
     * collision rewinds both bullets' reported positions to the start
     * of their own most recent movement.
     */
    private void moveBullets() {
        double half = config.robotSize() / 2;
        double wallMargin = config.bulletWallMargin();
        double width = config.battlefieldWidth();
        double height = config.battlefieldHeight();
        // Shuffled per-bullet processing order (slice 7), from this
        // round's "bullets" stream.
        List<BulletState> order = new ArrayList<>(bullets);
        Collections.shuffle(order, bulletRandom);
        for (BulletState bullet : order) {
            if (!bullet.active) {
                continue;
            }
            // Created this turn: it does not move until next turn,
            // and it has no movement segment yet.
            if (bullet.createdTurn == turn) {
                continue;
            }
            bullet.prevX = bullet.x;
            bullet.prevY = bullet.y;
            bullet.x += Math.sin(bullet.heading) * bullet.speed;
            bullet.y += Math.cos(bullet.heading) * bullet.speed;
            bullet.hasSegment = true;
            bullet.syncRobotBullet(null);
            // (b) Wall check: within the margin of any edge.
            if (bullet.x <= wallMargin || bullet.x >= width - wallMargin
                    || bullet.y <= wallMargin || bullet.y >= height - wallMargin) {
                destroyBullet(bullet);
                RobotHost owner = hostByIdentity(bullet.owner);
                if (owner != null) {
                    owner.queueEvent(new BulletMissedEvent(bullet.toBullet(null)));
                }
                recordBulletMissed(bullet);
                continue;
            }
            // (c) Robot check: the movement segment through the box.
            boolean hitRobot = false;
            for (RobotHost target : hosts) {
                if (!target.state.alive || target.identity.equals(bullet.owner)) {
                    continue;
                }
                // Axis-aligned bounding box (36x36), not a circle;
                // the segment (swept path), not just the end position.
                if (segmentHitsBox(bullet.prevX, bullet.prevY, bullet.x, bullet.y,
                        target.state.x, target.state.y, half)) {
                    destroyBullet(bullet);
                    bullet.syncRobotBullet(target.displayName);
                    double damage = Rules.getBulletDamage(bullet.power);
                    // Overkill cap (probe-proven 2026-12-02): score
                    // credit is damage capped at the victim's
                    // remaining energy — a power-3 killing blow on a
                    // 4-energy victim credits 4, not 16, and the
                    // kill bonus is 20% of the capped total. The
                    // hit bonus below is still paid in full.
                    double credited = Math.min(damage, Math.max(0, target.state.energy));
                    RobotHost owner = hostByIdentity(bullet.owner);
                    // Score first: the kill bonus is computed from the
                    // per-round damage map, which must include this hit.
                    if (owner != null) {
                        owner.score.scoreBulletDamage(target.identity, credited);
                        // No 100 cap: the old engine lets the hit bonus
                        // push energy above 100 (probe: a shooter
                        // reached 110 from five power-1 hit bonuses).
                        owner.state.energy = owner.state.energy + Rules.getBulletHitBonus(bullet.power);
                    }
                    damageRobot(target, damage, owner, "bullet");
                    // Events carry post-damage energy.
                    if (owner != null) {
                        owner.queueEvent(new BulletHitEvent(target.displayName, target.state.energy,
                                bullet.toBullet(target.displayName)));
                    }
                    target.queueEvent(new HitByBulletEvent(
                            normalizeRelative(bullet.heading - target.state.heading),
                            bullet.toBullet(target.displayName)));
                    recordBulletHit(bullet, target, credited);
                    hitRobot = true;
                    break;
                }
            }
            if (hitRobot) {
                continue;
            }
            // (d) Bullet check: this bullet's segment against every
            // other flying bullet's most recent segment. One bullet
            // destroys at most one other bullet per turn.
            for (BulletState other : bullets) {
                if (other == bullet || !other.active || !other.hasSegment
                        || other.owner.equals(bullet.owner)) {
                    continue;
                }
                if (segmentsIntersect(bullet.prevX, bullet.prevY, bullet.x, bullet.y,
                        other.prevX, other.prevY, other.x, other.y)) {
                    // Both destroyed at once, positions rewound to the
                    // start of their own most recent movement.
                    double ax = bullet.prevX, ay = bullet.prevY;
                    double bx = other.prevX, by = other.prevY;
                    destroyBullet(bullet);
                    destroyBullet(other);
                    bullet.x = ax;
                    bullet.y = ay;
                    other.x = bx;
                    other.y = by;
                    bullet.syncRobotBullet(other.ownerDisplayName);
                    other.syncRobotBullet(bullet.ownerDisplayName);
                    RobotHost ownerA = hostByIdentity(bullet.owner);
                    RobotHost ownerB = hostByIdentity(other.owner);
                    if (ownerA != null) {
                        ownerA.queueEvent(new BulletHitBulletEvent(
                                bullet.toBullet(other.ownerDisplayName),
                                other.toBullet(bullet.ownerDisplayName)));
                    }
                    if (ownerB != null && ownerB != ownerA) {
                        ownerB.queueEvent(new BulletHitBulletEvent(
                                other.toBullet(bullet.ownerDisplayName),
                                bullet.toBullet(other.ownerDisplayName)));
                    }
                    recordBulletHitBullet(bullet, other);
                    break;
                }
            }
        }
        // Exploding bullets tick down and are removed after
        // bulletExplosionTurns turns.
        for (BulletState bullet : bullets) {
            if (!bullet.active && bullet.explosionTurnsLeft > 0) {
                bullet.explosionTurnsLeft--;
            }
        }
        bullets.removeIf(b -> !b.active && b.explosionTurnsLeft <= 0);
    }

    /** Marks a bullet destroyed and starts its explosion countdown. */
    private void destroyBullet(BulletState bullet) {
        bullet.active = false;
        bullet.explosionTurnsLeft = config.bulletExplosionTurns();
        bullet.syncRobotBullet(null);
    }

    /**
     * Do the two movement segments intersect? The crossing point of
     * the infinite lines through them must lie on both segments,
     * endpoints included. Parallel segments — including collinear
     * ones, even if they overlap — never intersect (slice 7 spec).
     * A tiny epsilon on the parameters only guards the exact
     * endpoint-touch case against floating-point noise.
     */
    static boolean segmentsIntersect(double ax, double ay, double bx, double by,
                                     double cx, double cy, double dx, double dy) {
        double d1x = bx - ax, d1y = by - ay;
        double d2x = dx - cx, d2y = dy - cy;
        double denom = d1x * d2y - d1y * d2x;
        if (denom == 0.0) {
            return false;
        }
        double rx = cx - ax, ry = cy - ay;
        double t = (rx * d2y - ry * d2x) / denom;
        double u = (rx * d1y - ry * d1x) / denom;
        double eps = 1e-9;
        return t >= -eps && t <= 1 + eps && u >= -eps && u <= 1 + eps;
    }

    /**
     * Does the segment from (px, py) to (qx, qy) pass through the
     * axis-aligned box centred on (cx, cy) with half-size
     * {@code half}? Liang-Barsky clipping; touching the box counts.
     */
    static boolean segmentHitsBox(double px, double py, double qx, double qy,
                                  double cx, double cy, double half) {
        double dx = qx - px, dy = qy - py;
        double t0 = 0.0, t1 = 1.0;
        double[] p = {-dx, dx, -dy, dy};
        double[] q = {px - (cx - half), (cx + half) - px, py - (cy - half), (cy + half) - py};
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

    // ------------------------------------------------------------------
    // Robot-robot collisions (caller holds the lock)
    // ------------------------------------------------------------------

    /**
     * Robot-robot collisions (slice 4). The old engine CANCELS the
     * ramming robot's move: a probe robot driving into a stationary
     * one stops dead at its pre-move position (43.3 px away — the
     * move that would have overlapped is never applied), its
     * {@code ahead()} returns on the collision turn, both robots
     * take 0.6 damage and their velocities go to 0, and the pair
     * never grinds (one ram event per encounter, not one per turn).
     * So here a robot that moved toward the other this turn is
     * restored to its pre-move position and its move is cleared;
     * only when neither robot moved toward the other (they started
     * the turn already overlapping, e.g. a spawn overlap) do we
     * fall back to separating them to just touching.
     */
    private void checkRobotCollisions() {
        double minDist = config.robotSize();
        for (int i = 0; i < hosts.size(); i++) {
            for (int j = i + 1; j < hosts.size(); j++) {
                RobotHost a = hosts.get(i);
                RobotHost b = hosts.get(j);
                if (!a.state.alive || !b.state.alive) {
                    continue;
                }
                double dx = b.state.x - a.state.x;
                double dy = b.state.y - a.state.y;
                double dist = Math.hypot(dx, dy);
                if (dist >= minDist || dist == 0) {
                    continue;
                }
                // Who is the rammer: whoever moved toward the other
                // this turn (displacement, not velocity — the velocity
                // is already 0 when a move completes on this turn).
                boolean aRams = movingToward(a, b);
                boolean bRams = movingToward(b, a);
                if (aRams || bRams) {
                    // Cancel the ramming move(s): restore the
                    // pre-move position and clear the move, so the
                    // robot's ahead()/back() returns.
                    if (aRams) {
                        a.state.x = a.state.prevX;
                        a.state.y = a.state.prevY;
                        if (!a.skippedThisTurn) {
                            a.state.moveRemaining = 0;
                        }
                    }
                    if (bRams) {
                        b.state.x = b.state.prevX;
                        b.state.y = b.state.prevY;
                        if (!b.skippedThisTurn) {
                            b.state.moveRemaining = 0;
                        }
                    }
                    // If they are still overlapping (both moved into
                    // each other from an already-close start), fall
                    // back to separating them to just touching.
                    dx = b.state.x - a.state.x;
                    dy = b.state.y - a.state.y;
                    dist = Math.hypot(dx, dy);
                    if (dist < minDist && dist != 0) {
                        separateToTouching(a, b, dx, dy, dist, minDist);
                        if (!a.skippedThisTurn) {
                            a.state.moveRemaining = 0;
                        }
                        if (!b.skippedThisTurn) {
                            b.state.moveRemaining = 0;
                        }
                    }
                } else {
                    // Started the turn already overlapping: separate
                    // so they just touch, along the line of centers.
                    separateToTouching(a, b, dx, dy, dist, minDist);
                }
                // Score first: the ram kill bonus is computed from the
                // per-round damage map, which must include this hit.
                if (aRams) {
                    a.score.scoreRamDamage(b.identity, b.state.energy);
                }
                if (bRams) {
                    b.score.scoreRamDamage(a.identity, a.state.energy);
                }
                damageRobot(a, Rules.ROBOT_HIT_DAMAGE, bRams ? b : null, "ram");
                damageRobot(b, Rules.ROBOT_HIT_DAMAGE, aRams ? a : null, "ram");
                // Events carry post-damage energy.
                double bearingA = normalizeRelative(Math.atan2(dx, dy) - a.state.heading);
                double bearingB = normalizeRelative(Math.atan2(-dx, -dy) - b.state.heading);
                a.queueEvent(new HitRobotEvent(b.displayName, bearingA, b.state.energy, aRams));
                b.queueEvent(new HitRobotEvent(a.displayName, bearingB, a.state.energy, bRams));
                recordRobotHit(a, b, aRams, bRams);
                a.state.velocity = 0;
                b.state.velocity = 0;
            }
        }
    }

    /** Push the pair apart along the line of centers so they just touch. */
    private void separateToTouching(RobotHost a, RobotHost b, double dx, double dy, double dist, double minDist) {
        double push = (minDist - dist) / 2;
        double nx = dx / dist;
        double ny = dy / dist;
        a.state.x -= nx * push;
        a.state.y -= ny * push;
        b.state.x += nx * push;
        b.state.y += ny * push;
    }

    /**
     * True when the mover's displacement this turn has a component
     * toward the other robot. A robot that did not move this turn
     * cannot be the rammer.
     */
    private boolean movingToward(RobotHost mover, RobotHost other) {
        double mx = mover.state.x - mover.state.prevX;
        double my = mover.state.y - mover.state.prevY;
        if (mx == 0 && my == 0) {
            return false;
        }
        double dx = other.state.x - mover.state.prevX;
        double dy = other.state.y - mover.state.prevY;
        return mx * dx + my * dy > 0;
    }

    // ------------------------------------------------------------------
    // Radar (caller holds the lock)
    // ------------------------------------------------------------------

    /**
     * Radar scans (slice 3). The rule, measured against the old engine
     * (Robocode 1.9.3.9) with probes and confirmed against its
     * {@code RobotPeer} bytecode:
     *
     * <ul>
     *   <li>The scan tests the radar's swept arc for this turn against
     *       each other robot's axis-aligned 36x36 bounding box
     *       (centered on the robot, {@code x +/- 18, y +/- 18}, NOT
     *       rotated by heading). The arc runs from the previous turn's
     *       radar heading to the current one, in the direction the radar
     *       turned, with radius 1200. A scan fires iff the arc
     *       intersects the box, at most one event per target per turn.
     *       A zero-width sweep (radar did not turn) never fires on its
     *       own: a stationary radar produces no scans, however close the
     *       target's bearing is to the radar heading.</li>
     *   <li>{@code scan()} forces the check to run even with the
     *       radar frozen: then a scan fires whenever the radar's
     *       current heading lies inside the target's angular span.
     *       The scan call itself ticks a turn (probe-proven
     *       2026-12-02), so a scan()+execute() loop with a frozen
     *       radar fires on about every other in-beam turn.</li>
     *   <li>Droids have no radar and never scan.</li>
     * </ul>
     *
     * The arc-vs-box test was verified FP=0 / FN=0 on 1415 testable
     * probe turns (249 scans, clockwise sweeps at 1 and 45 deg/turn)
     * and on 166 scans of a counter-clockwise run, using probe robots
     * on the old engine. The event's fields (bearing relative to the
     * body heading, distance, target heading and velocity) are the
     * same as before.
     */
    private void doRadarScans() {
        for (RobotHost host : hosts) {
            if (!host.state.alive) {
                continue;
            }
            RobotState s = host.state;
            // Droids have no radar and never scan.
            boolean droid = host.robot instanceof Droid;
            double sweep = normalizeRelative(s.radarHeading - s.prevRadarHeading);
            for (RobotHost other : hosts) {
                if (other == host || !other.state.alive) {
                    continue;
                }
                double dx = other.state.x - s.x;
                double dy = other.state.y - s.y;
                double dist = Math.hypot(dx, dy);
                if (dist > Rules.RADAR_SCAN_RADIUS) {
                    continue;
                }
                boolean scanned = false;
                if (!droid) {
                    if (sweep != 0) {
                        scanned = scanArcHitsTarget(s, other.state, sweep);
                    } else if (s.rescanRequested || s.movedOrTurned) {
                        // Zero-width sweep: scan only when the scan
                        // flag is set (explicit scan, satisfied wait
                        // condition, or moved/turned this turn).
                        scanned = radarHeadingInTargetSpan(s, other.state);
                    }
                }
                if (scanned) {
                    double bearingTo = Math.atan2(dx, dy);
                    double bearing = normalizeRelative(bearingTo - s.heading);
                    host.queueEvent(new ScannedRobotEvent(other.displayName, other.state.energy,
                            bearing, dist, other.state.heading, other.state.velocity));
                    recordScan(host, other, dist);
                }
            }
            s.rescanRequested = false;
            s.movedOrTurned = false;
        }
    }

    /**
     * True when the radar's swept arc for this turn intersects the
     * target's 36x36 axis-aligned bounding box. The arc runs from
     * {@code prevRadarHeading} to {@code radarHeading} in the direction
     * of {@code sweep}; the box is tested through the angular span of
     * its four corners as seen from the scanner.
     */
    static boolean scanArcHitsTarget(RobotState s, RobotState target, double sweep) {
        if (sweep == 0) {
            return false;
        }
        double[] span = targetAngularSpan(s, target, s.prevRadarHeading);
        if (sweep > 0) {
            return span[0] <= sweep && span[1] >= 0;
        }
        return span[1] >= sweep && span[0] <= 0;
    }

    /**
     * True when the radar's current heading lies inside the target's
     * angular span (the {@code rescan()} case: the radar did not turn,
     * so the swept arc has zero width and the check is whether the
     * target is in the beam at all).
     */
    static boolean radarHeadingInTargetSpan(RobotState s, RobotState target) {
        double[] span = targetAngularSpan(s, target, s.radarHeading);
        return span[0] <= 0 && span[1] >= 0;
    }

    /**
     * The angular span of the target's 36x36 axis-aligned bounding box
     * as seen from the scanner, as {@code [min, max]} bearings relative
     * to {@code refHeading}. The four corner bearings are unwrapped
     * around the first corner so a span straddling the -pi/+pi seam is
     * measured correctly.
     */
    static double[] targetAngularSpan(RobotState s, RobotState target, double refHeading) {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        boolean first = true;
        double ref = 0;
        for (int i = 0; i < 4; i++) {
            double cx = target.x + (i % 2 == 0 ? -18.0 : 18.0);
            double cy = target.y + (i < 2 ? -18.0 : 18.0);
            double rel = normalizeRelative(Math.atan2(cx - s.x, cy - s.y) - refHeading);
            if (first) {
                ref = rel;
                first = false;
            } else {
                while (rel - ref > Math.PI) {
                    rel -= 2 * Math.PI;
                }
                while (rel - ref < -Math.PI) {
                    rel += 2 * Math.PI;
                }
            }
            min = Math.min(min, rel);
            max = Math.max(max, rel);
        }
        return new double[]{min, max};
    }

    // ------------------------------------------------------------------
    // Damage and death (caller holds the lock)
    // ------------------------------------------------------------------

    private void damageRobot(RobotHost victim, double amount, RobotHost damager, String kind) {
        if (!victim.state.alive) {
            return;
        }
        double energyBefore = victim.state.energy;
        victim.state.energy -= amount;
        if (victim.state.energy < 0) {
            // Energy never goes negative (probe: killing-blow
            // BulletHitEvent victim energy is 0, not -12).
            victim.state.energy = 0;
        }
        // Bullet and ram damage feed the shared inactivity
        // accumulator (spec section 13); wall damage and the drain
        // itself do not. A death counts as 10 more (see killRobot).
        // Only energy actually removed counts (overkill cap).
        if ("bullet".equals(kind) || "ram".equals(kind)) {
            addEnergyLoss(Math.min(amount, Math.max(0, energyBefore)));
        }
        if (damager != null) {
            victim.lastDamager = damager.identity;
            victim.lastDamageKind = kind;
        }
        if (victim.state.energy <= 0) {
            killRobot(victim, damager, kind);
        }
    }

    private void killRobot(RobotHost victim, RobotHost damager, String kind) {
        if (!victim.state.alive) {
            return;
        }
        victim.state.alive = false;
        victim.dead = true;
        victim.deathTurn = turn;
        // A death counts as 10 energy lost toward the inactivity
        // reset (spec section 13) — so a drain that kills a robot
        // resets the counter and stops the drain for the survivors.
        addEnergyLoss(10);
        // Placement (first/second/third) is scored at round end
        // (scorePlacementsLocked) so simultaneous deaths share it.
        if (damager != null && damager.state.alive) {
            if ("bullet".equals(kind)) {
                damager.score.scoreBulletKill(victim.identity);
            } else if ("ram".equals(kind)) {
                damager.score.scoreRamKill(victim.identity);
            }
        }
        victim.queueEvent(new DeathEvent());
        for (RobotHost other : hosts) {
            if (other != victim) {
                other.queueEvent(new RobotDeathEvent(victim.displayName));
            }
        }
        recordDeath(victim, damager, kind);
    }

    int aliveCount() {
        int n = 0;
        for (RobotHost host : hosts) {
            if (host.state.alive) {
                n++;
            }
        }
        return n;
    }

    private List<RobotHost> aliveHosts() {
        List<RobotHost> alive = new ArrayList<>();
        for (RobotHost host : hosts) {
            if (host.state.alive) {
                alive.add(host);
            }
        }
        return alive;
    }

    private RobotHost hostByIdentity(String identity) {
        for (RobotHost host : hosts) {
            if (host.identity.equals(identity)) {
                return host;
            }
        }
        return null;
    }

    private RobotStatus buildRobotStatus(RobotHost host) {
        RobotState s = host.state;
        return new RobotStatus(s.energy, s.x, s.y, s.heading, s.gunHeading, s.radarHeading,
                s.velocity, s.bodyTurnRemaining, s.radarTurnRemaining, s.gunTurnRemaining,
                s.moveRemaining, s.gunHeat, aliveCount() - 1, 0,
                // Round numbers are 0-based in the robot API (slice 6:
                // the old engine reports round 0 first).
                config.rounds(), round - 1,
                // The status clock must equal the StatusEvent's time
                // and the clock the handler observes (probe on the
                // original engine: statusTime == evTime == clock on
                // every turn). Passing the 0-based simulation label
                // `turn` here made status.getTime() one less than
                // both — a bot that reads its state from events and
                // checks scan freshness against the status clock
                // (jrm.Test0) then sees every scan as stale and never
                // aims or fires.
                eventTime());
    }

    void recordRobotError(RobotHost host, Throwable t) {
        if (battleEndedWritten) {
            return;
        }
        // Called on the robot's own thread: System.err there is
        // the routing stream (console capture), so engine
        // diagnostics go to the guard's real stderr directly.
        java.io.PrintStream err = outputGuard != null
                ? outputGuard.realErr : System.err;
        err.println("Robot " + host.identity + " failed: " + t);
        t.printStackTrace(err);
        try {
            recording.writeEvent("{\"type\":\"robot_error\",\"battleId\":" + Json.string(battleId.toString())
                    + ",\"round\":" + round + ",\"turn\":" + turn
                    + ",\"robot\":" + Json.string(host.identity)
                    + ",\"error\":" + Json.string(clip(String.valueOf(t), 512))
                    + ",\"stackTrace\":" + Json.string(stackTrace(t)) + "}");
        } catch (IOException e) {
            // Recording is best-effort on the error path.
        }
    }

    private static String stackTrace(Throwable t) {
        java.io.StringWriter writer = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(writer));
        String trace = writer.toString();
        return trace.length() > 4096 ? trace.substring(0, 4096) : trace;
    }

    // ------------------------------------------------------------------
    // Recording
    // ------------------------------------------------------------------

    private static void appendColors(StringBuilder sb, RobotState s) {
        StringBuilder colors = new StringBuilder();
        appendColor(colors, "body", s.bodyColor);
        appendColor(colors, "gun", s.gunColor);
        appendColor(colors, "radar", s.radarColor);
        appendColor(colors, "bullet", s.bulletColor);
        appendColor(colors, "scan", s.scanColor);
        if (colors.length() > 0) {
            sb.append(",\"colors\":{").append(colors).append('}');
        }
    }

    private static void appendColor(StringBuilder sb, String key,
                                    java.awt.Color color) {
        String hex = CapturingGraphics2D.colorJson(color);
        if (hex == null) {
            return;
        }
        if (sb.length() > 0) {
            sb.append(',');
        }
        sb.append(Json.string(key)).append(':').append(Json.string(hex));
    }

    /** Schema v2 console event (bounded in RobotHost). */
    void recordConsole(RobotHost host, String text) {
        if (battleEndedWritten) {
            return;
        }
        try {
            recording.writeEvent("{\"type\":\"console\",\"battleId\":"
                    + Json.string(battleId.toString())
                    + ",\"round\":" + Math.max(1, round)
                    + ",\"turn\":" + turn
                    + ",\"robot\":" + Json.string(host.identity)
                    + ",\"text\":" + Json.string(text) + "}");
        } catch (IOException e) {
            // Console capture is best-effort.
        }
    }

    /** Schema v2 paint event (bounded ops in CapturingGraphics2D). */
    void recordPaint(RobotHost host, java.util.List<String> ops,
                     boolean truncated) {
        if (battleEndedWritten) {
            return;
        }
        try {
            recording.writeEvent("{\"type\":\"paint\",\"battleId\":"
                    + Json.string(battleId.toString())
                    + ",\"round\":" + Math.max(1, round)
                    + ",\"turn\":" + turn
                    + ",\"robot\":" + Json.string(host.identity)
                    + (truncated ? ",\"truncated\":true" : "")
                    + ",\"ops\":[" + String.join(",", ops) + "]}");
        } catch (IOException e) {
            // Paint capture is best-effort.
        }
    }

    /** Schema v2 debug properties snapshot at round end (bounded). */
    private void recordDebugProperties(RobotHost host) {
        if (battleEndedWritten) {
            return;
        }
        java.util.Map<String, String> props =
                host.debugPropertiesSnapshot();
        // Null keys/values must never crash the round (F9).
        props.keySet().removeIf(k -> k == null);
        if (props.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        java.util.Set<String> seenKeys = new java.util.HashSet<>();
        boolean truncated = props.size() > 32;
        int count = 0;
        for (java.util.Map.Entry<String, String> entry
                : new java.util.TreeMap<>(props).entrySet()) {
            if (count >= 32) {
                break;
            }
            String key = clip(entry.getKey(), 128);
            if (!seenKeys.add(key)) {
                // Keys colliding after clipping: keep the first,
                // flag truncation instead of silent overwrite.
                truncated = true;
                continue;
            }
            count++;
            if (sb.length() > 0) {
                sb.append(',');
            }
            String value = String.valueOf(entry.getValue());
            if (key.length() < entry.getKey().length()
                    || value.length() > 128) {
                truncated = true;
            }
            sb.append(Json.string(key)).append(':')
                    .append(Json.string(clip(value, 128)));
        }
        writeEventOrThrow("{\"type\":\"debug_properties\",\"battleId\""
                + ":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"robot\":" + Json.string(host.identity)
                + (truncated ? ",\"truncated\":true" : "")
                + ",\"properties\":{" + sb + "}}");
    }

    private static String clip(String text, int max) {
        return text.length() > max ? text.substring(0, max) : text;
    }

    private void writeBattleStarted() throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"type\":\"battle_started\",\"schemaVersion\":2,\"battleId\":").append(Json.string(battleId.toString()));
        sb.append(",\"config\":").append(config.toJson());
        sb.append(",\"participants\":[");
        for (int i = 0; i < hosts.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(Json.string(hosts.get(i).identity));
        }
        sb.append("],\"participantDetails\":[");
        for (int i = 0; i < hosts.size(); i++) {
            RobotHost host = hosts.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"identity\":").append(Json.string(host.identity));
            sb.append(",\"name\":").append(Json.string(host.name));
            sb.append(",\"version\":")
                    .append(host.version == null
                            ? "null" : Json.string(host.version));
            sb.append(",\"displayName\":")
                    .append(Json.string(host.displayName));
            sb.append('}');
        }
        sb.append("]}");
        recording.writeEvent(sb.toString());
    }

    private void writeRoundStarted() throws IOException {
        recording.writeEvent("{\"type\":\"round_started\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + "}");
    }

    private void recordTurn() {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"type\":\"turn\",\"battleId\":").append(Json.string(battleId.toString()));
            sb.append(",\"round\":").append(round).append(",\"turn\":").append(turn);
            sb.append(",\"robots\":[");
            for (int i = 0; i < hosts.size(); i++) {
                RobotHost host = hosts.get(i);
                RobotState s = host.state;
                if (i > 0) {
                    sb.append(',');
                }
                sb.append("{\"name\":").append(Json.string(host.identity));
                sb.append(",\"alive\":").append(s.alive);
                sb.append(",\"x\":").append(Json.number(s.x));
                sb.append(",\"y\":").append(Json.number(s.y));
                sb.append(",\"heading\":").append(Json.number(Math.toDegrees(s.heading)));
                sb.append(",\"gunHeading\":").append(Json.number(Math.toDegrees(s.gunHeading)));
                sb.append(",\"radarHeading\":").append(Json.number(Math.toDegrees(s.radarHeading)));
                sb.append(",\"prevRadarHeading\":")
                        .append(Json.number(Math.toDegrees(s.prevRadarHeading)));
                sb.append(",\"velocity\":").append(Json.number(s.velocity));
                sb.append(",\"energy\":").append(Json.number(s.energy));
                sb.append(",\"gunHeat\":").append(Json.number(s.gunHeat));
                sb.append(",\"score\":").append(Json.number(host.score.totalScore()));
                appendColors(sb, s);
                sb.append('}');
            }
            sb.append("],\"bullets\":[");
            boolean firstBullet = true;
            for (BulletState b : bullets) {
                if (!b.active) {
                    continue;
                }
                if (!firstBullet) {
                    sb.append(',');
                }
                firstBullet = false;
                appendBullet(sb, b);
            }
            // Exploding bullets stay out of "bullets" (the validator
            // reconciles that array against unmatched shots), but
            // the replay needs them to draw the explosion.
            sb.append("],\"explosions\":[");
            boolean firstExplosion = true;
            for (BulletState b : bullets) {
                if (b.active || b.explosionTurnsLeft <= 0) {
                    continue;
                }
                if (!firstExplosion) {
                    sb.append(',');
                }
                firstExplosion = false;
                appendBullet(sb, b);
                // appendBullet closed the object; reopen by replacing
                // its final brace with the explosion countdown.
                sb.setLength(sb.length() - 1);
                sb.append(",\"explosionTurnsLeft\":")
                        .append(b.explosionTurnsLeft).append('}');
            }
            sb.append("]}");
            recording.writeEvent(sb.toString());
        } catch (IOException e) {
            throw new RuntimeException("recording failed", e);
        }
    }

    private static void appendBullet(StringBuilder sb, BulletState b) {
        sb.append("{\"owner\":").append(Json.string(b.owner));
        sb.append(",\"x\":").append(Json.number(b.x));
        sb.append(",\"y\":").append(Json.number(b.y));
        sb.append(",\"prevX\":").append(Json.number(b.prevX));
        sb.append(",\"prevY\":").append(Json.number(b.prevY));
        sb.append(",\"heading\":")
                .append(Json.number(Math.toDegrees(b.heading)));
        sb.append(",\"power\":").append(Json.number(b.power));
        if (b.color != null) {
            sb.append(",\"color\":").append(Json.string(b.color));
        }
        sb.append('}');
    }

    private void recordShot(RobotHost host, BulletState bullet) {
        writeEventOrThrow("{\"type\":\"shot\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"robot\":" + Json.string(host.identity)
                + ",\"power\":" + Json.number(bullet.power)
                + ",\"x\":" + Json.number(bullet.x)
                + ",\"y\":" + Json.number(bullet.y)
                + ",\"heading\":" + Json.number(Math.toDegrees(bullet.heading)) + "}");
    }

    private void recordBulletHit(BulletState bullet, RobotHost victim, double damage) {
        writeEventOrThrow("{\"type\":\"bullet_hit\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"shooter\":" + Json.string(bullet.owner)
                + ",\"victim\":" + Json.string(victim.identity)
                + ",\"power\":" + Json.number(bullet.power)
                + ",\"damage\":" + Json.number(damage)
                + ",\"victimEnergy\":" + Json.number(victim.state.energy) + "}");
    }

    private void recordBulletHitBullet(BulletState a, BulletState b) {
        writeEventOrThrow("{\"type\":\"bullet_hit_bullet\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"robotA\":" + Json.string(a.owner)
                + ",\"robotB\":" + Json.string(b.owner)
                + ",\"powerA\":" + Json.number(a.power)
                + ",\"powerB\":" + Json.number(b.power)
                + ",\"x\":" + Json.number(a.x)
                + ",\"y\":" + Json.number(a.y) + "}");
    }

    private void recordBulletMissed(BulletState bullet) {
        writeEventOrThrow("{\"type\":\"bullet_missed\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"shooter\":" + Json.string(bullet.owner) + "}");
    }

    private void recordScan(RobotHost scanner, RobotHost target, double distance) {
        writeEventOrThrow("{\"type\":\"scan\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"scanner\":" + Json.string(scanner.identity)
                + ",\"target\":" + Json.string(target.identity)
                + ",\"distance\":" + Json.number(distance) + "}");
    }

    private void recordRobotHit(RobotHost a, RobotHost b, boolean aRams, boolean bRams) {
        writeEventOrThrow("{\"type\":\"robot_hit\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"robotA\":" + Json.string(a.identity)
                + ",\"robotB\":" + Json.string(b.identity)
                + ",\"aRams\":" + aRams + ",\"bRams\":" + bRams + "}");
    }

    private void recordWallHit(RobotHost host, double damage) {
        writeEventOrThrow("{\"type\":\"wall_hit\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"robot\":" + Json.string(host.identity)
                + ",\"damage\":" + Json.number(damage) + "}");
    }

    private void recordDeath(RobotHost victim, RobotHost killer, String kind) {
        writeEventOrThrow("{\"type\":\"death\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"robot\":" + Json.string(victim.identity)
                + ",\"killer\":" + (killer == null ? "null" : Json.string(killer.identity))
                + ",\"cause\":" + Json.string(kind) + "}");
    }

    private void recordSkippedTurn(RobotHost host) {
        writeEventOrThrow("{\"type\":\"skipped_turn\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"robot\":" + Json.string(host.identity) + "}");
    }

    private void recordRoundEnded(String winner) {
        writeEventOrThrow("{\"type\":\"round_ended\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turns\":" + turn
                + ",\"winner\":" + (winner == null ? "null" : Json.string(winner)) + "}");
    }

    /**
     * The match was killed early (inactivity or inconclusive draws).
     * {@code turn} has already been incremented past the last applied
     * turn when this is called, so the kill turn is {@code turn - 1}.
     * The reason repeats on {@code battle_ended} as {@code endReason}.
     */
    private void recordMatchKilledLocked() {
        writeEventOrThrow("{\"type\":\"match_killed\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + (turn - 1)
                + ",\"reason\":" + Json.string(matchKilledReason) + "}");
    }

    private void writeBattleEnded(List<BattleResult> results) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"type\":\"battle_ended\",\"battleId\":").append(Json.string(battleId.toString()));
        sb.append(",\"endReason\":").append(Json.string(matchKilledReason == null ? "completed" : matchKilledReason));
        sb.append(",\"results\":[");
        for (int i = 0; i < results.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(results.get(i).toJsonObject());
        }
        sb.append("]}");
        recording.writeEvent(sb.toString());
    }

    private void writeEventOrThrow(String json) {
        try {
            recording.writeEvent(json);
        } catch (IOException e) {
            throw new RuntimeException("recording failed", e);
        }
    }

    // ------------------------------------------------------------------
    // Angle helpers (0 = north, positive clockwise)
    // ------------------------------------------------------------------

    static double normalizeAngle(double angle) {
        angle %= 2 * Math.PI;
        if (angle < 0) {
            angle += 2 * Math.PI;
        }
        return angle;
    }

    static double normalizeRelative(double angle) {
        angle %= 2 * Math.PI;
        if (angle > Math.PI) {
            angle -= 2 * Math.PI;
        } else if (angle < -Math.PI) {
            angle += 2 * Math.PI;
        }
        return angle;
    }

    static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
