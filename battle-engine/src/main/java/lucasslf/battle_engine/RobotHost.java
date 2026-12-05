package lucasslf.battle_engine;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.io.Serializable;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Vector;
import robocode.AdvancedRobot;
import robocode.BattleEndedEvent;
import robocode.Bullet;
import robocode.BulletHitBulletEvent;
import robocode.BulletHitEvent;
import robocode.BulletMissedEvent;
import robocode.Condition;
import robocode.CustomEvent;
import robocode.DeathEvent;
import robocode.Event;
import robocode.HitByBulletEvent;
import robocode.HitRobotEvent;
import robocode.HitWallEvent;
import robocode.JuniorRobot;
import robocode.MessageEvent;
import robocode.Robot;
import robocode.RobotDeathEvent;
import robocode.RoundEndedEvent;
import robocode.ScannedRobotEvent;
import robocode.SkippedTurnEvent;
import robocode.StatusEvent;
import robocode.WinEvent;
import robocode._RobotBase;
import robocode.exception.DeathException;
import robocode.exception.EventInterruptedException;
import robocode.exception.WinException;
import robocode.robotinterfaces.IBasicEvents;
import robocode.robotinterfaces.IBasicEvents2;
import robocode.robotinterfaces.IBasicEvents3;
import robocode.robotinterfaces.IAdvancedEvents;
import robocode.robotinterfaces.ITeamEvents;
import robocode.robotinterfaces.peer.IAdvancedRobotPeer;
import robocode.robotinterfaces.peer.IBasicRobotPeer;
import robocode.robotinterfaces.peer.IJuniorRobotPeer;
import robocode.robotinterfaces.peer.IStandardRobotPeer;
import robocode.robotinterfaces.peer.ITeamRobotPeer;

/**
 * One robot's host: the engine side of the {@code robocode.*} API.
 * Implements every peer interface, runs the robot on its own thread,
 * and enforces the turn gate.
 *
 * <h2>Turn gate (the threading model)</h2>
 * Robots run on their own threads; the engine advances one turn at a
 * time. A robot thread parks inside a blocking call (ahead, turn*,
 * execute, waitFor) until the engine has carried the command out.
 * The gate is a two-phase barrier per turn, guarded by the engine's
 * turn lock:
 * <ol>
 *   <li>Robot phase: each robot thread runs its code until it parks
 *       in a blocking call (or its run() returns, or it dies). A park
 *       records the turn it is waiting for ({@code parkedTurn}).</li>
 *   <li>Engine phase: once every live robot is parked for the
 *       current turn, the engine applies one turn of physics, queues
 *       events, bumps the turn counter and wakes the robots.</li>
 * </ol>
 * Because a robot only counts as parked for the turn it actually
 * waited for, the engine can never apply a turn while a robot is
 * still issuing commands — the turn order is deterministic for a
 * given config + seed. A robot that does not park within its
 * per-robot CPU budget ({@code maxTurnWaitMillis} of thread CPU
 * time, ten times that on the first turn — the old engine's slice,
 * probe-proven 2026-12-02) gets a skipped turn and the engine moves
 * on while its thread keeps working; the budget is accounted per
 * host, so a heavy opponent cannot starve a light robot out of its
 * turn the way the earlier shared wall-clock deadline did.
 *
 * <p>Events are delivered on the robot thread at turn boundaries:
 * when a robot wakes after a turn, it first dispatches its queued
 * events (in time/priority order), then resumes its blocking call.
 * Event handlers must not call blocking methods that wait on a
 * different condition — in slice 1 they run to completion before the
 * interrupted call resumes (Robocode's interrupt/resume semantics
 * are a later slice).
 */
public final class RobotHost implements IBasicRobotPeer, IStandardRobotPeer,
        IAdvancedRobotPeer, ITeamRobotPeer, IJuniorRobotPeer {

    final BattleEngine engine;
    /**
     * The robot instance fighting the current round. Swapped each
     * round by {@link #resetRobotForRound()} when {@link #robotClass}
     * is set (jar/class robots); instance robots keep the same
     * object every round. Non-final for that swap.
     */
    _RobotBase robot;
    /**
     * Class to instantiate a fresh robot from each round, or null
     * for an already-instantiated (test) robot, which is reused.
     * The class is loaded once per battle, so static state persists
     * across rounds — the old engine's behaviour (probe-proven:
     * LifecycleProbe's static counter runs 1,2,3... while its
     * instance identity changes every round).
     */
    final Class<? extends _RobotBase> robotClass;
    /** Short name (class name): display only, may repeat in a battle. */
    final String name;
    /** Participant index in battle order (0-based). */
    final int index;
    /**
     * Unique per-participant identity: the class name, suffixed
     * with {@code #<index+1>} when another participant shares the
     * class name (mirror pairing / two versions of one robot).
     * Results, recording, score keys, bullet ownership and the
     * data directory key on this, never on {@link #name} — two
     * same-classname robots must not collapse into one identity
     * (issue #87). Robot-visible names stay {@link #displayName}.
     */
    final String identity;
    /**
     * Thread group owning every thread attributable to this robot:
     * the main robot thread each round plus anything it spawns
     * (spawned threads inherit the group). CPU budget accounting
     * sums the whole group, so spawned/zombie threads are charged
     * to the robot that created them (issue #87). The group lives
     * for the whole battle, so a zombie thread from an earlier
     * round keeps being charged in later rounds.
     */
    final ThreadGroup threadGroup;
    /**
     * Robot-visible name: "name version" for jar robots (probe on
     * the original engine: own getName() is "probe.NameProbe 1.0",
     * scan/hit/bullet-owner names are "lucasslf.Wiggins 0.6").
     * Real bots parse this string — Derp threw
     * StringIndexOutOfBoundsException (index 16, length 16 =
     * "lucasslf.Wiggins" with no version to parse) — so every name
     * a robot can observe carries the version. Class/instance
     * (test) robots have no version; theirs is the plain name.
     */
    final String displayName;
    /** Jar version, or null for class/instance robots. */
    final String version;
    final RobotState state = new RobotState();
    final ScoreKeeper score = new ScoreKeeper();

    private Thread thread;
    volatile boolean dead;
    volatile boolean done;

    /** Parked accounting, guarded by {@link BattleEngine#lock}. */
    boolean parked;
    long parkedTurn = -1;
    /** True when this host is skipped for the turn being simulated. */
    boolean skippedThisTurn;
    /** Turn label on which this host died this round, or -1. */
    long deathTurn = -1;

    /**
     * Per-robot CPU budget accounting (pass 3). A CPU phase starts
     * when the engine begins waiting for this host to park and ends
     * when it parks; a host that overruns keeps the same phase
     * across skipped turns, so its total work is charged against
     * one budget, as on the old engine (busy 12 ms against a
     * ~5.4 ms slice skips 2 turns, not 1). Guarded by the lock.
     */
    private static final ThreadMXBean THREAD_MX = ManagementFactory.getThreadMXBean();
    private boolean cpuPhaseActive;
    private long cpuPhaseStartCpuNanos = -1;
    long cpuPhaseStartTurn = -1;
    /**
     * CPU burned by this robot's static initializers/constructor on
     * the engine thread (load + per-round re-instantiation), to be
     * charged against its first CPU phase of the round (issue
     * #156). Without this, constructor precomputation was free
     * every round. Guarded by the engine lock / battle setup.
     */
    private long pendingCpuDebtNanos;

    /** Current thread CPU time, or -1 when unavailable. */
    static long currentThreadCpuNanos() {
        return THREAD_MX.isThreadCpuTimeSupported()
                ? THREAD_MX.getCurrentThreadCpuTime() : -1;
    }

    /** Adds engine-thread robot-code CPU to the pending debt. */
    void addCpuDebt(long nanos) {
        if (nanos > 0) {
            pendingCpuDebtNanos += nanos;
        }
    }

    /**
     * Condition currently being waited on in {@link #waitFor}, if
     * any. It is tested at the start of every event dispatch (as
     * on the old engine, where a wait condition is tested twice
     * per turn: once at dispatch, once by the wait loop) without
     * queueing a CustomEvent.
     */
    private volatile Condition waitCondition;
    private volatile boolean waitConditionSatisfied;

    /**
     * Event-dispatch nesting depth on the robot thread: &gt; 0 while a
     * batch of events is being dispatched to handlers. A blocking call
     * made from inside a handler (the classic case is {@code execute()}
     * from {@code onStatus}) re-enters {@link #awaitCondition} with the
     * depth above zero; that re-entrant wait must not drain and dispatch
     * the next batch, or the new batch's handlers run (and park again)
     * before the current batch finishes, starving the current batch's
     * remaining events forever. Real-bot evidence (jrm.Test0 1.0, scope
     * probe 2026-12-01): run() returns immediately, onStatus polls
     * getAllEvents()/getGunHeat() and calls execute() every turn; its
     * ScannedRobotEvents were queued and drained in the same batch as
     * the StatusEvent but never dispatched (0 shots in 50 rounds), so
     * its target tracking never started. On the original engine the
     * scan handler runs (Test0 bullet damage 801 vs Wiggins, 4968 vs a
     * stationary target). With the drain gated on depth 0, the
     * re-entrant execute() still advances the turn (the engine
     * simulates while the thread is parked), then the current batch
     * finishes — the scan dispatches one turn late, as on the original
     * engine — and only then does the outer wait drain the next batch.
     */
    private int dispatchDepth;

    /** Queued events, guarded by the engine lock. */
    private final List<Event> pendingEvents = new ArrayList<>();
    /**
     * Events in the batch currently being dispatched that have not
     * been dispatched yet, in dispatch order. This is what
     * getAllEvents() lists (probe-proven 2026-12-02: on the old
     * engine onStatus lists [CustomEvent, ScannedRobotEvent],
     * onCustomEvent lists [ScannedRobotEvent], and onScannedRobot
     * lists [] — the remaining queue, never the current or already
     * dispatched events, and never the StatusEvent).
     */
    private volatile List<Event> dispatchQueue = List.of();
    /** Priority of the handler currently running, or null outside one. */
    private volatile Integer currentHandlerPriority;
    /** Handler priorities marked interruptible via setInterruptible. */
    private final Set<Integer> interruptiblePriorities = new HashSet<>();
    /** Clock at which custom conditions were last tested. */
    private long lastCustomTestClock = Long.MIN_VALUE;

    /**
     * Aim-assist heading for a basic robot's fire() from a scan
     * handler (see dispatchBatch): body heading plus scan bearing.
     * Null for advanced robots — their fire() uses the gun heading
     * at call time, lead included (probe-proven 2026-12-02).
     */
    private Double scanFireHeading;

    // Per-robot collection caps (issue #156): unbounded custom
    // events/debug properties/priorities let one robot grow the
    // shared sandbox heap (and the engine-thread debug sort)
    // without limit. Caps match the recording bounds.
    static final int MAX_CUSTOM_EVENTS = 64;
    static final int MAX_DEBUG_PROPERTIES = 32;
    static final int MAX_EVENT_PRIORITIES = 32;
    static final int MAX_DEBUG_TEXT_CHARS = 128;

    private final List<Condition> customEvents = new ArrayList<>();
    private final Map<String, Integer> eventPriorities = new HashMap<>();
    private final Map<String, String> debugProperties = new HashMap<>();
    private final List<MessageEvent> messageEvents = new ArrayList<>();
    private File dataDirectory;

    // Recording schema v2 capture bounds (docs/recording-schema.md).
    static final int MAX_CONSOLE_CHARS_PER_BATTLE = 32_768;
    static final int MAX_CONSOLE_LINE_CHARS = 512;
    static final long MAX_PAINT_OPS_PER_BATTLE = 50_000;
    final CapturingGraphics2D.PaintBuffer paintBuffer =
            new CapturingGraphics2D.PaintBuffer();
    private long consoleChars;
    private boolean consoleTruncationMarked;
    private long lastPaintRoundTurn = -1;
    private boolean paintDisabled;
    /** True once run() has been entered this round (F7). */
    private volatile boolean runStarted;
    /** True while onPaint is executing on the robot thread. */
    private volatile boolean inPaint;
    private volatile long paintStartCpuNanos = -1;
    private volatile long paintCpuNanosInPhase;
    private final PrintStream consoleOut;

    /** Line-buffered capture of robot.out into console events. */
    private final class ConsoleOutputStream extends OutputStream {
        private final StringBuilder line = new StringBuilder();
        // Incremental decoder: a multi-byte UTF-8 sequence split
        // across writes must not decode to replacement chars (F9).
        private final java.nio.charset.CharsetDecoder decoder =
                StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(
                                java.nio.charset.CodingErrorAction.REPLACE)
                        .onUnmappableCharacter(
                                java.nio.charset.CodingErrorAction.REPLACE);
        private byte[] leftover = new byte[0];

        @Override
        public synchronized void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public synchronized void write(byte[] bytes, int off, int len) {
            byte[] chunk = new byte[leftover.length + len];
            System.arraycopy(leftover, 0, chunk, 0, leftover.length);
            System.arraycopy(bytes, off, chunk, leftover.length, len);
            java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(chunk);
            java.nio.CharBuffer out = java.nio.CharBuffer.allocate(
                    chunk.length + 2);
            decoder.decode(in, out, false);
            leftover = new byte[in.remaining()];
            in.get(leftover);
            out.flip();
            appendText(out.toString());
        }

        private void appendText(String text) {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\n') {
                    emitLine();
                } else if (c != '\r'
                        && line.length() < MAX_CONSOLE_LINE_CHARS) {
                    line.append(c);
                }
            }
        }

        @Override
        public synchronized void flush() {
            // A flush mid-line must not split the line into two
            // console events (F9); only newline / round end emits.
        }

        /** Emit any partial line (round/battle end). */
        synchronized void finishLine() {
            if (leftover.length > 0) {
                java.nio.CharBuffer out = java.nio.CharBuffer.allocate(
                        leftover.length + 2);
                decoder.decode(java.nio.ByteBuffer.wrap(leftover),
                        out, true);
                decoder.reset();
                leftover = new byte[0];
                out.flip();
                appendText(out.toString());
            }
            if (line.length() > 0) {
                emitLine();
            }
        }

        private void emitLine() {
            String text = line.toString();
            line.setLength(0);
            synchronized (RobotHost.this) {
                // Issue #152: charge text.length() + 1 (the newline)
                // so empty lines are bounded too, and clip the line
                // to the remaining budget instead of recording past
                // the cap the validator enforces. Capture must never
                // invalidate a battle the robot played legally.
                long remaining = MAX_CONSOLE_CHARS_PER_BATTLE
                        - consoleChars;
                if (remaining <= 0) {
                    return;
                }
                if (text.length() + 1L > remaining) {
                    // Mark truncation in-band, inside the budget,
                    // instead of silently dropping the tail (F9).
                    String marker = "...[console truncated]";
                    if (!consoleTruncationMarked
                            && remaining > marker.length() + 1) {
                        text = text.substring(0, (int) Math.max(0,
                                remaining - 1 - marker.length()))
                                + marker;
                        consoleTruncationMarked = true;
                    } else {
                        text = text.substring(0,
                                (int) Math.max(0, remaining - 1));
                    }
                }
                consoleChars += text.length() + 1L;
            }
            engine.recordConsole(RobotHost.this, text);
        }
    }

    private final ConsoleOutputStream consoleStream =
            new ConsoleOutputStream();

    void flushConsole() {
        consoleStream.finishLine();
    }

    /**
     * This robot's bounded console capture: {@code robot.out} and,
     * via {@link RobotOutputGuard}, the robot thread group's
     * {@code System.out}/{@code System.err} writes.
     */
    PrintStream consoleOut() {
        return consoleOut;
    }

    Map<String, String> debugPropertiesSnapshot() {
        synchronized (engine.lock) {
            return new HashMap<>(debugProperties);
        }
    }

    /**
     * Dispatch onPaint once per turn (after a batch carrying a
     * StatusEvent) and flush captured paint ops — including any
     * drawn via getGraphics() in handlers — as one paint event.
     * Paint exceptions disable painting for this robot instead of
     * killing its thread.
     */
    private void dispatchPaint(List<Event> events) {
        boolean hasStatus = events.stream()
                .anyMatch(e -> e instanceof StatusEvent);
        long roundTurn = engine.round * 1_000_000L + engine.turn;
        // F7: never dispatch onPaint before run() starts (state
        // initialized in run() does not exist yet, and a throw
        // there must not disable painting), and paint CPU is not
        // charged to the per-turn budget (old Robocode painted
        // GUI-side). Gameplay API calls from onPaint are no-ops
        // via the inPaint guard on the peer mutators.
        if (hasStatus && runStarted && !paintDisabled
                && !paintBuffer.exhausted()
                && roundTurn != lastPaintRoundTurn) {
            lastPaintRoundTurn = roundTurn;
            inPaint = true;
            paintStartCpuNanos = currentThreadCpuNanos();
            try {
                if (robot instanceof robocode.robotinterfaces.IPaintEvents painter) {
                    painter.onPaint(new CapturingGraphics2D(paintBuffer));
                }
            } catch (Throwable t) {
                paintDisabled = true;
                engine.recordRobotError(this, t);
            } finally {
                long end = currentThreadCpuNanos();
                if (paintStartCpuNanos >= 0 && end >= paintStartCpuNanos) {
                    paintCpuNanosInPhase += end - paintStartCpuNanos;
                }
                paintStartCpuNanos = -1;
                inPaint = false;
            }
        }
        List<String> ops = paintBuffer.drain();
        if (!ops.isEmpty()) {
            engine.recordPaint(this, ops, paintBuffer.exhausted());
        }
    }

    private long currentThreadCpuNanos() {
        if (!THREAD_MX.isThreadCpuTimeSupported()) {
            return -1;
        }
        return THREAD_MX.getThreadCpuTime(
                Thread.currentThread().getId());
    }

    /** Last robot that damaged this one, and how (bullet/ram/wall/self). */
    String lastDamager;
    String lastDamageKind;

    RobotHost(BattleEngine engine, _RobotBase robot, String name, String version,
              Class<? extends _RobotBase> robotClass, int index, String identity) {
        this.engine = engine;
        this.robot = robot;
        this.name = name;
        this.index = index;
        this.identity = identity;
        this.threadGroup = new ThreadGroup("robot-" + identity);
        this.displayName = version == null ? name : name + " " + version;
        this.version = version;
        this.robotClass = robotClass;
        this.consoleOut = new PrintStream(
                consoleStream, true, StandardCharsets.UTF_8);
    }

    /**
     * Prepare the robot for a new round. Jar/class robots get a
     * FRESH instance — the old engine re-instantiates per round
     * (probe-proven by LifecycleProbe). A fresh instance starts
     * with its constructor/field-initializer state, which is what
     * keeps round 2+ from crashing on state the previous round
     * nulled: BeepBoop's enemyState is null at round-2 start on a
     * reused instance (its own onRoundEnded nulls it) and its first
     * doTurn dereferences it — on the old engine the fresh instance
     * carries the non-null initial state, so it never NPEs.
     *
     * <p>Per-instance host state is cleared with the swap, so a
     * robot that does not re-register a custom event or priority in
     * run() does not carry round 1's registrations into round 2.
     * Battle state that must persist — the score, the data
     * directory, the name — lives outside the robot object and is
     * untouched. Instance (test) robots are reused as-is.
     */
    void resetRobotForRound() {
        if (robotClass != null) {
            // Constructor/field initializers run robot code: pin
            // the TCCL to the robot's loader (issue #86).
            ClassLoader previousTccl =
                    Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(
                    robotClass.getClassLoader());
            try {
                robot = robotClass.getDeclaredConstructor().newInstance();
            } catch (ReflectiveOperationException | RuntimeException
                    | Error e) {
                // Constructor throwables arrive wrapped in
                // InvocationTargetException; linkage Errors do not.
                // Either way this robot cannot start the round —
                // the engine attributes it by host index (#149).
                throw new IllegalStateException("cannot re-instantiate robot " + identity, e);
            } finally {
                Thread.currentThread().setContextClassLoader(previousTccl);
            }
            customEvents.clear();
            eventPriorities.clear();
            debugProperties.clear();
            messageEvents.clear();
            pendingEvents.clear();
            dispatchQueue = List.of();
            currentHandlerPriority = null;
            interruptiblePriorities.clear();
            lastCustomTestClock = Long.MIN_VALUE;
        }
        // Painting state is per-round (F7): one transient onPaint
        // throw must not disable painting for the whole battle.
        paintDisabled = false;
        runStarted = false;
        lastPaintRoundTurn = -1;
        robot.setPeer(this);
        robot.setOut(consoleOut);
    }



    // ------------------------------------------------------------------
    // Thread lifecycle
    // ------------------------------------------------------------------

    void startRound() {
        dead = false;
        done = false;
        cpuPhaseActive = false;
        cpuPhaseStartCpuNanos = -1;
        cpuPhaseStartTurn = -1;
        parkedOverBudget = false;
        waitCondition = null;
        waitConditionSatisfied = false;
        thread = new Thread(threadGroup, this::runRobotThread,
                "robot-" + identity + "-round-" + engine.round);
        thread.setDaemon(true);
        thread.start();
    }

    private void runRobotThread() {
        // Robot code runs on this thread: its TCCL is the robot's
        // own (allowlist) loader, never the engine classpath
        // (issue #86, review finding 10).
        if (robotClass != null) {
            Thread.currentThread().setContextClassLoader(
                    robotClass.getClassLoader());
        }
        try {
            // Deliver the round-start status notice (clock 0) before
            // run() is invoked, as on the original engine.
            List<Event> initial;
            synchronized (engine.lock) {
                initial = drainPendingEventsLocked();
            }
            if (!initial.isEmpty()) {
                dispatchEvents(initial);
            }
            runStarted = true;
            robot.run();
            // run() returned normally. The old engine keeps
            // dispatching events to a robot whose run() has returned
            // — probe-proven: a ReturnProbe whose run() only sets the
            // radar spinning and returns scores 3712 (bullet damage
            // 2917) on the old engine, 0 shots here before this fix.
            // Derp and Test0 are built this way (their run() returns
            // in 0-11 ms) and went completely inert here. So park on
            // the turn gate and dispatch events until the round ends:
            // death, win, or round end throws out of awaitCondition
            // and is caught below as a normal end, exactly like a
            // run() that blocks in execute().
            awaitCondition(() -> false);
        } catch (DeathException | WinException e) {
            // Normal end: the robot died or won the round.
        } catch (RoundEndedException e) {
            // Normal end: the round finished while blocked.
        } catch (Throwable t) {
            engine.recordRobotError(this, t);
        } finally {
            // Mark done first so the turn gate never waits on a
            // finished thread, even if an event handler throws below.
            done = true;
            // Drain whatever is left (Death/Win/RoundEnded/BattleEnded)
            // so handlers still run even if run() already returned.
            // The dispatch itself throws the control-flow exception
            // for Death/Win/RoundEnded — that is the normal end of
            // the thread, not an error, so swallow it here.
            List<Event> remaining;
            synchronized (engine.lock) {
                remaining = drainPendingEventsLocked();
            }
            try {
                dispatchEvents(remaining);
            } catch (DeathException | WinException | RoundEndedException e) {
                // Normal end.
            }
            synchronized (engine.lock) {
                engine.lock.notifyAll();
            }
        }
    }


    void joinRound() {
        Thread t = thread;
        if (t != null && t.isAlive()) {
            try {
                t.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (t.isAlive()) {
                t.interrupt();
            }
        }
        // Spawned threads get the same round-end interrupt; any
        // that ignore it stay in the group and keep being charged
        // against this robot's CPU budget in later rounds.
        threadGroup.interrupt();
    }

    // ------------------------------------------------------------------
    // Turn gate
    // ------------------------------------------------------------------

    /**
     * Parks the robot thread until {@code done} becomes true (evaluated
     * under the turn lock after every engine turn), the robot dies, or
     * the round ends. Pending events are dispatched on wake, before
     * the condition is re-checked.
     */
    private void awaitCondition(java.util.function.BooleanSupplier done) {
        while (true) {
            List<Event> toDispatch;
            synchronized (engine.lock) {
                if (done.getAsBoolean()) {
                    return;
                }
                if (dead) {
                    throw new DeathException();
                }
                if (!engine.roundActive) {
                    throw new RoundEndedException();
                }
                checkInterruptLocked();
                if (dispatchDepth == 0 && !pendingEvents.isEmpty()) {
                    // Events are already queued (the previous batch's
                    // handler advanced the turn with execute(),
                    // queueing this batch): dispatch them now instead
                    // of parking for another turn first. Parking here
                    // made the execute()-in-onStatus pattern lag one
                    // more turn per batch (batches merged 1, 2, 3, ...
                    // statuses; scans dispatched many turns stale;
                    // custom conditions tested ~30 times in 178 turns)
                    // and jrm.Test0 still never fired. On the original
                    // engine the next status dispatches on time
                    // (ExecProbe: onStatus enter clock increments by
                    // exactly 1; the same-turn scan dispatches after
                    // onStatus returns, one turn late).
                    toDispatch = drainPendingEventsLocked();
                } else {
                    parked = true;
                    parkedTurn = engine.turn;
                    engine.lock.notifyAll();
                    try {
                        engine.lock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    parked = false;
                    // Re-entrant wait from inside a handler
                    // (dispatchDepth > 0): park until the condition
                    // holds but do NOT drain the next batch — the
                    // outer dispatch loop must finish the current
                    // batch first (see dispatchDepth).
                    toDispatch = dispatchDepth == 0
                            ? drainPendingEventsLocked()
                            : null;
                }
            }
            if (toDispatch != null) {
                // Even an empty drain dispatches: checkCustomEvents
                // (custom conditions are tested every wake).
                dispatchEvents(toDispatch);
            }
        }
    }

    /**
     * Interruptible-handler check (caller holds the lock). A handler
     * that marked its priority interruptible and then blocks is
     * unwound with EventInterruptedException when a pending event of
     * equal or higher priority arrives (probe-proven 2026-12-02: a
     * scan handler that setInterruptible(true) and blocks in
     * turnGunRight(180) is interrupted by the next scan; with
     * setInterruptible(false) it runs to completion and the scans
     * generated meanwhile are dropped as stale). StatusEvents do
     * not interrupt — they arrive every turn and the old engine
     * still let the handler run until the next scan.
     */
    private void checkInterruptLocked() {
        if (dispatchDepth == 0 || currentHandlerPriority == null
                || !interruptiblePriorities.contains(currentHandlerPriority)) {
            return;
        }
        for (Event event : pendingEvents) {
            if (!(event instanceof StatusEvent)
                    && event.getPriority() >= currentHandlerPriority) {
                throw new EventInterruptedException(currentHandlerPriority);
            }
        }
    }

    /** True when this host counts as parked for the engine's current turn. */
    boolean parkedForCurrentTurn() {
        return done || dead || (parked && parkedTurn == engine.turn);
    }

    /**
     * Cumulative CPU per thread id in this robot's group, plus the
     * total for threads that have since died (their CPU time is no
     * longer readable, so the last observed value is retired into
     * the total instead of vanishing from the accounting).
     * Guarded by the engine lock.
     */
    private final Map<Long, Long> cpuByThreadId = new HashMap<>();
    private long retiredCpuNanos;

    /**
     * Total CPU time of every thread attributable to this robot
     * (main thread + spawned/zombie threads in its group), in
     * nanoseconds, or -1 if CPU time is unavailable. Caller holds
     * the lock.
     */
    private long threadCpuNanos() {
        if (!THREAD_MX.isThreadCpuTimeSupported()) {
            return -1;
        }
        Thread[] threads = new Thread[Math.max(16, threadGroup.activeCount() * 2)];
        int count = threadGroup.enumerate(threads, true);
        Set<Long> live = new HashSet<>();
        long liveTotal = 0;
        for (int i = 0; i < count; i++) {
            long id = threads[i].getId();
            live.add(id);
            long cpu = THREAD_MX.getThreadCpuTime(id);
            if (cpu >= 0) {
                cpuByThreadId.put(id, cpu);
                liveTotal += cpu;
            } else {
                liveTotal += cpuByThreadId.getOrDefault(id, 0L);
            }
        }
        // Retire threads that died since the last snapshot: their
        // last observed CPU stays in the total permanently.
        cpuByThreadId.keySet().removeIf(id -> {
            if (live.contains(id)) {
                return false;
            }
            retiredCpuNanos += cpuByThreadId.get(id);
            return true;
        });
        return retiredCpuNanos + liveTotal;
    }

    /**
     * True when a spawned thread in this robot's group (not the
     * main robot thread) is actively running. Caller holds the lock.
     */
    boolean hasBurningSpawnedThread() {
        Thread[] threads = new Thread[Math.max(16, threadGroup.activeCount() * 2)];
        int count = threadGroup.enumerate(threads, true);
        for (int i = 0; i < count; i++) {
            if (threads[i] != thread && threads[i].isAlive()
                    && threads[i].getState() == Thread.State.RUNNABLE) {
                return true;
            }
        }
        return false;
    }

    /** Set when a parked robot is skipped for spawned-thread CPU. */
    boolean parkedOverBudget;

    /**
     * Start this host's CPU phase if one is not already running
     * (caller holds the lock). The snapshot is taken before the
     * engine releases the lock to wait, so no robot code for this
     * turn has run yet — parked robots cannot resume until the
     * engine waits. A host still working from a previous turn
     * keeps its original phase (and budget).
     */
    void beginCpuPhase() {
        if (!cpuPhaseActive) {
            cpuPhaseActive = true;
            cpuPhaseStartTurn = engine.turn;
            long now = threadCpuNanos();
            // Charge pending constructor/static-init debt by
            // back-dating the phase start (issue #156).
            cpuPhaseStartCpuNanos = now < 0 ? now
                    : now - pendingCpuDebtNanos;
            pendingCpuDebtNanos = 0;
            paintCpuNanosInPhase = 0;
        }
    }

    /**
     * Ends a parked-over-budget phase, retaining CPU consumed
     * beyond {@code budgetNanos} as debt against the next phase
     * so a multi-budget constructor/spawned-thread overrun skips
     * proportionally many turns instead of one.
     */
    void settleCpuPhase(long budgetNanos) {
        if (cpuPhaseActive) {
            long now = threadCpuNanos();
            if (now >= 0) {
                pendingCpuDebtNanos += Math.max(0,
                        now - cpuPhaseStartCpuNanos - budgetNanos);
            }
        }
        clearCpuPhase();
    }

    /** End the CPU phase: the host parked (caller holds the lock). */
    void clearCpuPhase() {
        cpuPhaseActive = false;
        cpuPhaseStartCpuNanos = -1;
        cpuPhaseStartTurn = -1;
    }

    /**
     * True when this host has consumed more than {@code budgetNanos}
     * of thread CPU time in its current phase. Falls back to false
     * when CPU time is unavailable; the wall-clock safety bound in
     * the engine then governs.
     */
    boolean cpuBudgetExceeded(long budgetNanos) {
        // cpuPhaseStartCpuNanos may be negative: pending debt
        // back-dates it below the thread group's CPU total.
        if (!cpuPhaseActive) {
            return false;
        }
        long now = threadCpuNanos();
        if (now < 0) {
            return false;
        }
        long paintCpu = paintCpuNanosInPhase;
        if (inPaint && paintStartCpuNanos >= 0) {
            // Paint in progress right now is not budgeted either;
            // the wall-clock safety bound still caps a hung paint.
            long robotThreadCpu = thread == null ? -1
                    : THREAD_MX.getThreadCpuTime(thread.getId());
            if (robotThreadCpu >= paintStartCpuNanos) {
                paintCpu += robotThreadCpu - paintStartCpuNanos;
            }
        }
        return now - cpuPhaseStartCpuNanos - paintCpu > budgetNanos;
    }

    /** Robot thread state, for the sleeping/blocked check. */
    Thread.State threadState() {
        Thread t = thread;
        return t == null ? Thread.State.TERMINATED : t.getState();
    }

    /** Queue an event for this robot (called by the engine, under the lock). */
    void queueEvent(Event event) {
        event.setTime(engine.eventTime());
        applyUserPriority(event);
        pendingEvents.add(event);
    }

    /**
     * Drop queued non-critical events when a turn is skipped: the
     * old engine clears the robot's queue and queues skipped-turn
     * notices instead (spec section 4), so a robot busy in a
     * handler does not then work through a backlog of stale
     * statuses/scans, busy-waiting in each. Caller holds the lock.
     */
    void clearPendingEventsForSkippedTurn() {
        pendingEvents.removeIf(event -> !isCritical(event));
    }

    /** Queue an event with an explicit time (skipped turns only). */
    void queueEventAt(Event event, long time) {
        event.setTime(time);
        applyUserPriority(event);
        pendingEvents.add(event);
    }

    /**
     * A priority set via setEventPriority overrides the event class
     * default for dispatch ordering (probe on the original engine:
     * with ScannedRobotEvent raised to 90, getAllEvents lists
     * [ScannedRobotEvent, CustomEvent] — 90 above the custom
     * condition's 80; the class default 10 would sort it after).
     * Called under the engine lock.
     */
    private void applyUserPriority(Event event) {
        Integer priority = eventPriorities.get(event.getClass().getSimpleName());
        if (priority != null) {
            event.setPriority(priority);
        }
    }

    private List<Event> drainPendingEventsLocked() {
        if (pendingEvents.isEmpty()) {
            return List.of();
        }
        List<Event> events = new ArrayList<>(pendingEvents);
        pendingEvents.clear();
        events.sort(null); // Event.compareTo: time, then priority desc
        return events;
    }

    /** Dispatch events on the robot thread (outside the turn lock). */
    private void dispatchEvents(List<Event> events) {
        dispatchDepth++;
        try {
            dispatchBatch(events);
        } finally {
            dispatchDepth--;
        }
    }

    private void dispatchBatch(List<Event> events) {
        // Custom conditions are tested at the START of dispatch and
        // satisfied ones join this batch as CustomEvents (original
        // engine, AllEventsProbe: polled from onStatus, getAllEvents
        // returns the current turn's events — scans, custom events,
        // hits — but never the StatusEvent itself; a gunCool custom
        // event is present from the turn the gun cools). jrm.Test0
        // polls getAllEvents every turn for its scan + gunCool
        // trigger; with custom events dispatched separately after the
        // batch and never listed, it never aimed or fired. Merging
        // them here also puts onCustomEvent in priority order among
        // the batch, as on the original engine.
        List<CustomEvent> custom = collectCustomEvents();
        if (!custom.isEmpty()) {
            events = new ArrayList<>(events);
            events.addAll(custom);
            events.sort(null); // Event.compareTo: time, then priority desc
        }
        // Staleness: events older than the current clock minus 2 are
        // dropped, except critical ones (spec section 14; probe:
        // a non-interruptible scan handler blocking for 9 turns
        // never receives the scans generated meanwhile — the next
        // scan dispatched is fresh). Without this, a bot whose
        // handler blocks (or whose thread is deadline-starved)
        // acts on a batch of stale enemy states.
        long clock = engine.turn;
        List<Event> fresh = new ArrayList<>(events.size());
        for (Event event : events) {
            if (event.getTime() >= clock - 2 || isCritical(event)) {
                fresh.add(event);
            }
        }
        events = fresh;
        // Lifecycle events (round-ended/win/death/battle-ended) do
        // not stop the batch: on the old engine every handler in
        // the batch runs, in priority order — RoundEnded, then Win,
        // then RobotDeath (probe-proven 2026-12-02). Our control
        // flow exceptions are deferred until the batch completes,
        // so learning bots that save state in onWin/onDeath/
        // onRoundEnded all get their call.
        RuntimeException deferred = null;
        for (int i = 0; i < events.size(); i++) {
            Event event = events.get(i);
            dispatchQueue = List.copyOf(events.subList(i + 1, events.size()));
            currentHandlerPriority = event.getPriority();
            try {
            if (event instanceof ScannedRobotEvent e) {
                // Aim assist is basic-robots only (probe-proven
                // 2026-12-02: an AdvancedRobot that aims +30 degrees
                // off the direct bearing in its scan handler and
                // calls fire(1) deals 0 damage to a stationary
                // target on the old engine — its lead is honored —
                // while forcing the scan bearing here dealt 5000.
                // A basic Robot with gun and radar together gets
                // the assist: the bullet flies along body heading
                // plus the scan bearing. Advanced robots' bullets
                // always follow the gun heading at call time.)
                boolean basic = robot instanceof Robot
                        && !(robot instanceof AdvancedRobot);
                if (basic) {
                    double bodyHeading;
                    boolean gunRadarTogether;
                    synchronized (engine.lock) {
                        bodyHeading = state.heading;
                        gunRadarTogether = Math.abs(BattleEngine.normalizeAngle(
                                state.gunHeading - state.radarHeading)) < 1e-9;
                    }
                    if (gunRadarTogether) {
                        scanFireHeading = BattleEngine.normalizeAngle(
                                bodyHeading + e.getBearingRadians());
                    }
                }
                try {
                    dispatchEvent(robot, event);
                } finally {
                    scanFireHeading = null;
                }
            } else {
                dispatchEvent(robot, event);
            }
            } catch (EventInterruptedException ex) {
                // An interruptible handler was unwound by a pending
                // event; the batch continues and the interrupting
                // event dispatches in the next batch.
            } catch (DeathException | WinException | RoundEndedException ex) {
                if (deferred == null) {
                    deferred = ex;
                }
            }
        }
        currentHandlerPriority = null;
        dispatchQueue = List.of();
        dispatchPaint(events);
        if (deferred != null) {
            throw deferred;
        }
    }

    /** Critical events are always delivered, however stale. */
    private static boolean isCritical(Event event) {
        return event instanceof BattleEndedEvent
                || event instanceof RoundEndedEvent
                || event instanceof DeathEvent
                || event instanceof WinEvent
                || event instanceof SkippedTurnEvent
                || event instanceof CustomEvent;
    }

    /**
     * Test registered conditions (robot thread, at dispatch start)
     * and return a CustomEvent for each satisfied one, stamped with
     * the current clock. Conditions are tested at most once per
     * clock value: our dispatch can run several batches in one turn
     * (execute-in-handler, deadline starvation), and re-testing
     * produced duplicate CustomEvents for the same turn (probe:
     * gunCool dispatched 10x at t=30 here, once per turn on the
     * old engine).
     */
    private List<CustomEvent> collectCustomEvents() {
        if ((customEvents.isEmpty() && waitCondition == null)
                || engine.turn == lastCustomTestClock) {
            return List.of();
        }
        lastCustomTestClock = engine.turn;
        // The wait condition is tested at dispatch start too
        // (probe-proven 2026-12-02, pass 3: a clock wait condition
        // is tested twice per turn on the old engine — once at
        // dispatch, once by the wait loop — and the dispatch test
        // is the one that returns the wait when it turns true).
        Condition waiting = waitCondition;
        if (waiting != null && testWaitCondition(waiting)) {
            waitConditionSatisfied = true;
        }
        List<CustomEvent> result = new ArrayList<>();
        for (Condition condition : List.copyOf(customEvents)) {
            boolean test;
            try {
                test = condition.test();
            } catch (Throwable t) {
                test = false;
            }
            if (test) {
                CustomEvent event = new CustomEvent(condition);
                event.setTime(engine.eventTime());
                result.add(event);
            }
        }
        return result;
    }

    /** Deliver one event to its handler on the robot thread. */
    static void dispatchEvent(_RobotBase robot, Event event) {
        if (robot instanceof JuniorRobot junior) {
            if (event instanceof ScannedRobotEvent e) {
                junior.setScannedRobot(e);
            } else if (event instanceof HitByBulletEvent e) {
                junior.setHitByBullet(e);
            } else if (event instanceof HitRobotEvent e) {
                junior.setHitRobot(e);
            } else if (event instanceof HitWallEvent e) {
                junior.setHitWall(e);
            }
            return;
        }
        IBasicEvents listener = ((Robot) robot).getBasicEventListener();
        if (event instanceof StatusEvent e) {
            listener.onStatus(e);
        } else if (event instanceof ScannedRobotEvent e) {
            listener.onScannedRobot(e);
        } else if (event instanceof HitByBulletEvent e) {
            listener.onHitByBullet(e);
        } else if (event instanceof BulletHitEvent e) {
            listener.onBulletHit(e);
        } else if (event instanceof BulletHitBulletEvent e) {
            listener.onBulletHitBullet(e);
        } else if (event instanceof BulletMissedEvent e) {
            listener.onBulletMissed(e);
        } else if (event instanceof HitRobotEvent e) {
            listener.onHitRobot(e);
        } else if (event instanceof HitWallEvent e) {
            listener.onHitWall(e);
        } else if (event instanceof RobotDeathEvent e) {
            listener.onRobotDeath(e);
        } else if (event instanceof DeathEvent e) {
            listener.onDeath(e);
            throw new DeathException();
        } else if (event instanceof WinEvent e) {
            listener.onWin(e);
            throw new WinException();
        } else if (event instanceof SkippedTurnEvent e) {
            if (listener instanceof IAdvancedEvents adv) {
                adv.onSkippedTurn(e);
            }
        } else if (event instanceof CustomEvent e) {
            if (listener instanceof IAdvancedEvents adv) {
                adv.onCustomEvent(e);
            }
        } else if (event instanceof RoundEndedEvent e) {
            ((IBasicEvents3) listener).onRoundEnded(e);
            throw new RoundEndedException();
        } else if (event instanceof BattleEndedEvent e) {
            ((IBasicEvents2) listener).onBattleEnded(e);
            throw new RoundEndedException();
        } else if (event instanceof MessageEvent e) {
            if (listener instanceof ITeamEvents team) {
                team.onMessageReceived(e);
            }
        }
        // PaintEvent / Key / Mouse events are never fired headless.
    }

    // ------------------------------------------------------------------
    // Peer: state getters
    // ------------------------------------------------------------------

    @Override
    public String getName() {
        return displayName;
    }

    @Override
    public long getTime() {
        return engine.turn;
    }

    @Override
    public double getEnergy() {
        synchronized (engine.lock) {
            // Net of queued shots (old engine: energy drops the
            // moment setFireBullet is called — probe-proven).
            double energy = state.energy;
            for (RobotState.PendingFire pending : state.pendingFires) {
                energy -= pending.power();
            }
            return energy;
        }
    }

    @Override
    public double getX() {
        synchronized (engine.lock) {
            return state.x;
        }
    }

    @Override
    public double getY() {
        synchronized (engine.lock) {
            return state.y;
        }
    }

    @Override
    public double getVelocity() {
        synchronized (engine.lock) {
            return state.velocity;
        }
    }

    @Override
    public double getBodyHeading() {
        synchronized (engine.lock) {
            return state.heading;
        }
    }

    @Override
    public double getGunHeading() {
        synchronized (engine.lock) {
            return state.gunHeading;
        }
    }

    @Override
    public double getRadarHeading() {
        synchronized (engine.lock) {
            return state.radarHeading;
        }
    }

    @Override
    public double getGunHeat() {
        synchronized (engine.lock) {
            // Gross of queued shots (old engine: heat jumps the
            // moment setFireBullet is called — probe-proven).
            double heat = state.gunHeat;
            for (RobotState.PendingFire pending : state.pendingFires) {
                heat = Math.max(heat, robocode.Rules.getGunHeat(pending.power()));
            }
            return heat;
        }
    }

    @Override
    public double getBattleFieldWidth() {
        return engine.config.battlefieldWidth();
    }

    @Override
    public double getBattleFieldHeight() {
        return engine.config.battlefieldHeight();
    }

    @Override
    public int getOthers() {
        return engine.aliveCount() - 1;
    }

    @Override
    public int getNumSentries() {
        return 0;
    }

    @Override
    public int getNumRounds() {
        return engine.config.rounds();
    }

    @Override
    public int getRoundNum() {
        // 0-based, like the old engine (measured slice 6: the old
        // engine's getRoundNum() is 0 in the first round).
        return engine.round - 1;
    }

    @Override
    public int getSentryBorderSize() {
        return engine.config.sentryBorderSize();
    }

    @Override
    public double getGunCoolingRate() {
        return engine.config.gunCoolingRate();
    }

    @Override
    public double getDistanceRemaining() {
        synchronized (engine.lock) {
            return state.moveRemaining;
        }
    }

    @Override
    public double getBodyTurnRemaining() {
        synchronized (engine.lock) {
            return state.bodyTurnRemaining;
        }
    }

    @Override
    public double getGunTurnRemaining() {
        synchronized (engine.lock) {
            return state.gunTurnRemaining;
        }
    }

    @Override
    public double getRadarTurnRemaining() {
        synchronized (engine.lock) {
            return state.radarTurnRemaining;
        }
    }

    @Override
    public double getRobotSize() {
        return engine.config.robotSize();
    }

    // ------------------------------------------------------------------
    // Peer: blocking commands
    // ------------------------------------------------------------------

    /**
     * Peer-input sanitisation (issue #156): NaN commands become 0
     * (a no-op remainder) instead of poisoning position/heading
     * state into a recording the validator must reject, and
     * infinities clamp to a large finite remainder instead of a
     * command that can never complete.
     */
    static double sanitizeCommand(double value) {
        if (Double.isNaN(value)) {
            return 0;
        }
        return Math.max(-1_000_000.0, Math.min(1_000_000.0, value));
    }

    @Override
    public void move(double distance) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.moveRemaining = sanitizeCommand(distance);
            state.overDrive = false;
        }
        awaitCondition(() -> state.moveRemaining == 0);
    }

    @Override
    public void turnBody(double radians) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.bodyTurnRemaining = sanitizeCommand(radians);
        }
        awaitCondition(() -> state.bodyTurnRemaining == 0);
    }

    /**
     * Blocking gun turn. Probe-measured on the old engine (snapshot
     * batch, clean half-cycles): after a gun turn completes, the
     * robot idles for exactly one turn before its next command takes
     * effect — the old engine's half-cycle is 37 turns (18 move +
     * 18 gun-turn + 1 idle), not 36. The idle turn is what makes a
     * stationary victim stay put one turn longer, which is a major
     * contributor to the hit-rate gap (slice 8 batch 0.368/0.351 vs
     * old 0.418/0.424). The extra execute() below reproduces it: the
     * robot observes the gun turn complete, waits one more turn doing
     * nothing (gun still cools, no scan — it neither moves nor turns),
     * and only then returns so the next command is submitted. A
     * zero turn is a no-op and waits for nothing.
     */
    @Override
    public void turnGun(double radians) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.gunTurnRemaining = sanitizeCommand(radians);
        }
        awaitCondition(() -> state.gunTurnRemaining == 0);
        if (sanitizeCommand(radians) != 0) {
            execute();
        }
    }

    @Override
    public void turnRadar(double radians) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.radarTurnRemaining = sanitizeCommand(radians);
        }
        awaitCondition(() -> state.radarTurnRemaining == 0);
    }

    @Override
    public void turnAndMove(double turnRadians, double distance) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.bodyTurnRemaining = sanitizeCommand(turnRadians);
            state.moveRemaining = sanitizeCommand(distance);
            state.overDrive = false;
        }
        awaitCondition(() -> state.bodyTurnRemaining == 0 && state.moveRemaining == 0);
    }

    @Override
    public void execute() {
        if (inPaint) return; // paint-phase guard (F7)
        long turnAtCall;
        synchronized (engine.lock) {
            turnAtCall = engine.turn;
        }
        awaitCondition(() -> engine.turn > turnAtCall);
    }

    @Override
    public void getCall() {
        execute();
    }

    @Override
    public void setCall() {
        // No-op: the engine drives turns; robots wait via getCall()/execute().
    }

    /**
     * Wait until {@code condition} is true. Old-engine semantics
     * (probe-proven 2026-12-02, pass 3): the condition is tested
     * once at entry, the wait always ticks at least one turn even
     * when the condition is already true, it is tested again at
     * the start of every event dispatch and after every tick, and
     * a condition that is already true before a tick sets the
     * scan flag for that tick (a stationary robot with a frozen
     * radar scans during an already-true wait). Ours previously
     * returned immediately on an already-true condition and never
     * set the scan flag.
     */
    @Override
    public void waitFor(Condition condition) {
        if (inPaint) return; // paint-phase guard (F7)
        boolean satisfied = testWaitCondition(condition);
        Condition previous = waitCondition;
        waitCondition = condition;
        waitConditionSatisfied = false;
        try {
            while (true) {
                if (satisfied) {
                    synchronized (engine.lock) {
                        state.rescanRequested = true;
                    }
                }
                execute();
                if (waitConditionSatisfied) {
                    return;
                }
                satisfied = testWaitCondition(condition);
                if (satisfied) {
                    return;
                }
            }
        } finally {
            waitCondition = previous;
            waitConditionSatisfied = false;
        }
    }

    private boolean testWaitCondition(Condition condition) {
        try {
            return condition.test();
        } catch (Throwable t) {
            return true;
        }
    }

    // ------------------------------------------------------------------
    // Peer: firing
    // ------------------------------------------------------------------

    @Override
    public Bullet fire(double power) {
        if (inPaint) return null; // paint-phase guard (F7)
        // Blocking fire: queues the shot along the gun heading at
        // call time (except a basic robot's scan-handler fire with
        // gun and radar together, which gets the aim assist), then
        // ticks a turn (probe-proven 2026-12-02: fire() advances
        // the clock by one and the gun turn queued before it
        // completes during that tick; ours returned immediately).
        double heading = scanFireHeading != null ? scanFireHeading : state.gunHeading;
        Bullet bullet = queueFire(power, heading);
        execute();
        return bullet;
    }

    @Override
    public Bullet setFire(double power) {
        if (inPaint) return null; // paint-phase guard (F7)
        // Non-blocking fire: the bullet flies along the gun
        // heading at call time (probe-proven 2026-12-02:
        // setTurnGunRight(20) then setFireBullet(1) produces a
        // bullet heading equal to the pre-turn gun heading, not
        // the heading after the gun turns). Resolving the heading
        // after the next turn's rotation gave every shot up to
        // 20 degrees of extra gun turn the old engine never gave.
        return queueFire(power, state.gunHeading);
    }

    /**
     * Queue a shot for the next engine turn. Firing is applied by
     * the engine in host order (see BattleEngine.applyTurn), so the
     * order of shots — and the recording — never depends on thread
     * scheduling. The returned Bullet is a provisional snapshot:
     * the real bullet is created at the next turn, when gun heat
     * and energy are checked, and the shot may still be refused
     * there. (Slice 1 deviation from Robocode, where fire() creates
     * the bullet immediately.) Slice 4: the bullet starts at the
     * firing robot's centre and first moves on the turn after it is
     * created, matching the old engine's probe-measured timing.
     * The bullet's heading is the heading passed in here: the gun
     * heading at call time, or the scan-time bearing for a basic
     * robot's scan-handler fire() with gun and radar together
     * (aim assist). Probe-proven 2026-12-02 for both fire() and
     * setFire(): a gun turn queued before the shot does not
     * change the bullet's heading.
     *
     * @param heading the bullet heading, resolved at call time
     */
    private Bullet queueFire(double power, Double heading) {
        // Old-engine semantics (probe-proven 2026-12-02): NaN is
        // rejected (null); power is clamped to [0.1, 3] (3.5 -> 3.0,
        // 0.05/-1 -> 0.1); firing while the gun is hot — including
        // heat from a shot queued earlier this execution — returns
        // null and queues nothing.
        if (Double.isNaN(power)) {
            return null;
        }
        double clamped = Math.max(robocode.Rules.MIN_BULLET_POWER,
                Math.min(robocode.Rules.MAX_BULLET_POWER, power));
        synchronized (engine.lock) {
            if (getGunHeat() > 0 || getEnergy() <= 0) {
                return null;
            }
            clamped = Math.min(clamped, getEnergy());
            double snapshotHeading = heading != null ? heading : state.gunHeading;
            Bullet bullet = new Bullet(state.x, state.y, snapshotHeading, clamped,
                    displayName, null, true, -1);
            state.pendingFires.add(new RobotState.PendingFire(clamped, heading, bullet));
            return bullet;
        }
    }

    // ------------------------------------------------------------------
    // Peer: stop / resume / adjust
    // ------------------------------------------------------------------

    @Override
    public void stop(boolean overwrite) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.stopped = true;
            if (overwrite) {
                state.moveRemaining = 0;
                state.bodyTurnRemaining = 0;
                state.gunTurnRemaining = 0;
                state.radarTurnRemaining = 0;
            }
        }
    }

    @Override
    public void resume() {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.stopped = false;
        }
    }

    @Override
    public void setStop(boolean overwrite) {
        stop(overwrite);
    }

    @Override
    public void setResume() {
        resume();
    }

    @Override
    public void setAdjustGunForBodyTurn(boolean independent) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.adjustGunForBodyTurn = independent;
        }
    }

    @Override
    public void setAdjustRadarForGunTurn(boolean independent) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.adjustRadarForGunTurn = independent;
        }
    }

    @Override
    public void setAdjustRadarForBodyTurn(boolean independent) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.adjustRadarForBodyTurn = independent;
        }
    }

    @Override
    public boolean isAdjustGunForBodyTurn() {
        synchronized (engine.lock) {
            return state.adjustGunForBodyTurn;
        }
    }

    @Override
    public boolean isAdjustRadarForGunTurn() {
        synchronized (engine.lock) {
            return state.adjustRadarForGunTurn;
        }
    }

    @Override
    public boolean isAdjustRadarForBodyTurn() {
        synchronized (engine.lock) {
            return state.adjustRadarForBodyTurn;
        }
    }

    @Override
    public void setMaxTurnRate(double degreesPerTurn) {
        if (Double.isNaN(degreesPerTurn)) {
            return;
        }
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.maxTurnRateRadians =
                    Math.toRadians(sanitizeCommand(degreesPerTurn));
        }
    }

    @Override
    public void setMaxVelocity(double velocity) {
        if (Double.isNaN(velocity)) {
            return;
        }
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.maxVelocity = Math.max(0, Math.min(velocity,
                    robocode.Rules.MAX_VELOCITY));
        }
    }

    @Override
    public void setInterruptible(boolean interruptible) {
        if (inPaint) return; // paint-phase guard (F7)
        // Marks the current handler's priority interruptible (or
        // not): a blocking call in such a handler is unwound with
        // EventInterruptedException when an equal/higher-priority
        // event is pending (probe-proven 2026-12-02).
        state.interruptible = interruptible;
        Integer priority = currentHandlerPriority;
        if (priority != null) {
            synchronized (engine.lock) {
                if (interruptible) {
                    interruptiblePriorities.add(priority);
                } else {
                    interruptiblePriorities.remove(priority);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Peer: set* (non-blocking) commands
    // ------------------------------------------------------------------

    @Override
    public void setMove(double distance) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.moveRemaining = sanitizeCommand(distance);
            state.overDrive = false;
        }
    }

    // set* (non-blocking) commands REPLACE the pending remainder
    // instead of adding to it — probe-measured on the old engine:
    // a setTurnGunRight(90) followed by setTurnGunRight(10) leaves
    // gunTurnRemaining == 0 after one turn, not 60. Real bots
    // re-issue setTurnGunRight(bearingError) every turn; adding would
    // make the gun spin at max rate forever and the bot never fire.
    // setMove already replaced; the blocking turns below replace too,
    // matching the old engine's interruption semantics (a turn issued
    // while run() is blocked in another turn aborts the pending one).

    @Override
    public void setTurnBody(double radians) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.bodyTurnRemaining = sanitizeCommand(radians);
        }
    }

    @Override
    public void setTurnGun(double radians) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.gunTurnRemaining = sanitizeCommand(radians);
        }
    }

    @Override
    public void setTurnRadar(double radians) {
        if (inPaint) return; // paint-phase guard (F7)
        synchronized (engine.lock) {
            state.radarTurnRemaining = sanitizeCommand(radians);
        }
    }

    @Override
    public void rescan() {
        if (inPaint) return; // paint-phase guard (F7)
        // The scan call itself ticks a turn (probe-proven
        // 2026-12-02: scan() advances the clock by one on the old
        // engine, in run() and in a scan handler; ours only set
        // the flag). It also marks the current handler's priority
        // interruptible, so a fresh scan can restart the handler.
        synchronized (engine.lock) {
            state.rescanRequested = true;
        }
        setInterruptible(true);
        execute();
    }

    // ------------------------------------------------------------------
    // Peer: cosmetics, graphics, debug
    // ------------------------------------------------------------------

    @Override
    public void setBodyColor(Color color) {
        synchronized (engine.lock) {
            state.bodyColor = color;
        }
    }

    @Override
    public void setGunColor(Color color) {
        synchronized (engine.lock) {
            state.gunColor = color;
        }
    }

    @Override
    public void setRadarColor(Color color) {
        synchronized (engine.lock) {
            state.radarColor = color;
        }
    }

    @Override
    public void setBulletColor(Color color) {
        synchronized (engine.lock) {
            state.bulletColor = color;
        }
    }

    @Override
    public void setScanColor(Color color) {
        synchronized (engine.lock) {
            state.scanColor = color;
        }
    }

    @Override
    public Graphics2D getGraphics() {
        // Schema v2: captured into the paint event for this turn
        // (bounded; see CapturingGraphics2D). Non-null always —
        // real bots paint into it every turn. After painting is
        // disabled, ops go to a throwaway buffer (F7 consistency).
        return paintDisabled
                ? new CapturingGraphics2D(
                        new CapturingGraphics2D.PaintBuffer())
                : new CapturingGraphics2D(paintBuffer);
    }

    @Override
    public void setDebugProperty(String key, String value) {
        // Null key NPE'd the engine at round end; null value is a
        // removal. Keys/values clip to the recording bound at set
        // time and the map is capped (issue #156).
        if (key == null) {
            return;
        }
        String clippedKey = clipDebugText(key);
        synchronized (engine.lock) {
            if (value == null) {
                debugProperties.remove(clippedKey);
            } else if (debugProperties.containsKey(clippedKey)
                    || debugProperties.size() < MAX_DEBUG_PROPERTIES) {
                debugProperties.put(clippedKey, clipDebugText(value));
            }
        }
    }

    private static String clipDebugText(String text) {
        return text.length() > MAX_DEBUG_TEXT_CHARS
                ? text.substring(0, MAX_DEBUG_TEXT_CHARS) : text;
    }

    // ------------------------------------------------------------------
    // Peer: events, priorities, custom events
    // ------------------------------------------------------------------

    @Override
    public List<Event> getAllEvents() {
        // The remaining event queue: events not yet dispatched,
        // never the StatusEvent (probe-proven 2026-12-02).
        List<Event> result = new ArrayList<>();
        for (Event event : dispatchQueue) {
            if (!(event instanceof StatusEvent)) {
                result.add(event);
            }
        }
        synchronized (engine.lock) {
            List<Event> pending = new ArrayList<>(pendingEvents);
            pending.sort(null);
            for (Event event : pending) {
                if (!(event instanceof StatusEvent)) {
                    result.add(event);
                }
            }
        }
        return result;
    }

    @Override
    public List<StatusEvent> getStatusEvents() {
        return filterEvents(StatusEvent.class);
    }

    @Override
    public List<BulletMissedEvent> getBulletMissedEvents() {
        return filterEvents(BulletMissedEvent.class);
    }

    @Override
    public List<BulletHitBulletEvent> getBulletHitBulletEvents() {
        return filterEvents(BulletHitBulletEvent.class);
    }

    @Override
    public List<BulletHitEvent> getBulletHitEvents() {
        return filterEvents(BulletHitEvent.class);
    }

    @Override
    public List<HitByBulletEvent> getHitByBulletEvents() {
        return filterEvents(HitByBulletEvent.class);
    }

    @Override
    public List<HitRobotEvent> getHitRobotEvents() {
        return filterEvents(HitRobotEvent.class);
    }

    @Override
    public List<HitWallEvent> getHitWallEvents() {
        return filterEvents(HitWallEvent.class);
    }

    @Override
    public List<RobotDeathEvent> getRobotDeathEvents() {
        return filterEvents(RobotDeathEvent.class);
    }

    @Override
    public List<ScannedRobotEvent> getScannedRobotEvents() {
        return filterEvents(ScannedRobotEvent.class);
    }

    private <T extends Event> List<T> filterEvents(Class<T> type) {
        List<T> result = new ArrayList<>();
        for (Event event : getAllEvents()) {
            if (type.isInstance(event)) {
                result.add(type.cast(event));
            }
        }
        return result;
    }

    @Override
    public void setEventPriority(String eventClass, int priority) {
        if (eventClass == null) {
            return;
        }
        String clipped = clipDebugText(eventClass);
        synchronized (engine.lock) {
            if (eventPriorities.containsKey(clipped)
                    || eventPriorities.size() < MAX_EVENT_PRIORITIES) {
                eventPriorities.put(clipped, priority);
            }
        }
    }

    @Override
    public int getEventPriority(String eventClass) {
        if (eventClass == null) {
            return 0;
        }
        Integer custom = eventPriorities.get(eventClass);
        if (custom != null) {
            return custom;
        }
        return defaultEventPriority(eventClass);
    }

    /** Robocode's default priorities, read off the 1.9.3.9 event classes. */
    static int defaultEventPriority(String eventClass) {
        if (eventClass == null) {
            return 0;
        }
        return switch (eventClass) {
            case "ScannedRobotEvent" -> 10;
            case "HitByBulletEvent" -> 20;
            case "HitWallEvent" -> 30;
            case "HitRobotEvent" -> 40;
            case "BulletHitEvent" -> 50;
            case "BulletHitBulletEvent" -> 55;
            case "BulletMissedEvent" -> 60;
            case "RobotDeathEvent" -> 70;
            // Registry default is 0 on the old engine (probe-proven
            // 2026-12-02); a CustomEvent's own priority comes from
            // its Condition (default 80).
            case "CustomEvent" -> 0;
            case "MessageEvent" -> 75;
            case "StatusEvent" -> 99;
            case "WinEvent", "SkippedTurnEvent", "BattleEndedEvent" -> 100;
            case "RoundEndedEvent" -> 110;
            case "DeathEvent" -> -1;
            case "PaintEvent" -> 5;
            default -> 0;
        };
    }

    @Override
    public void addCustomEvent(Condition condition) {
        if (condition == null) {
            return;
        }
        synchronized (engine.lock) {
            if (customEvents.size() < MAX_CUSTOM_EVENTS) {
                customEvents.add(condition);
            }
        }
    }

    @Override
    public void removeCustomEvent(Condition condition) {
        synchronized (engine.lock) {
            customEvents.remove(condition);
        }
    }

    @Override
    public void clearAllEvents() {
        synchronized (engine.lock) {
            customEvents.clear();
            pendingEvents.clear();
        }
    }

    // ------------------------------------------------------------------
    // Peer: data files
    // ------------------------------------------------------------------

    @Override
    public File getDataDirectory() {
        if (dataDirectory == null) {
            File dir = new File(System.getProperty("java.io.tmpdir"),
                    "battle-engine" + File.separator + engine.battleId + File.separator + identity);
            dir.mkdirs();
            dataDirectory = dir;
            robocode.RobocodeFileOutputStream.registerDataDirectory(dir);
        }
        return dataDirectory;
    }

    @Override
    public File getDataFile(String filename) {
        File dir = getDataDirectory();
        File file = new File(dir, filename);
        try {
            // Old engine (probe-proven 2026-12-02): getDataFile
            // creates the empty file, and only plain file names in
            // the robot's own data directory are allowed — a
            // subpath throws AccessControlException.
            if (!dir.getCanonicalFile().equals(file.getCanonicalFile().getParentFile())) {
                throw new java.security.AccessControlException(
                        "Preventing " + displayName + " from access to: " + file.getPath()
                                + ": You may not read another robot's data directory.");
            }
            file.createNewFile();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot create data file " + file, e);
        }
        return file;
    }

    @Override
    public long getDataQuotaAvailable() {
        // 200000 minus bytes currently in the data directory (old
        // engine: quota decreases as data files grow — probe-proven
        // 2026-12-02).
        long used = 0;
        File[] files = getDataDirectory().listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile()) {
                    used += file.length();
                }
            }
        }
        return Math.max(0, 200_000 - used);
    }

    // ------------------------------------------------------------------
    // Peer: teams (no teams configured in this system — slice 1)
    // ------------------------------------------------------------------

    @Override
    public String[] getTeammates() {
        // No teams configured in this system, and the old engine
        // returns null (not an empty array) for a lone robot —
        // probe-measured. Real bots null-check this to detect "no
        // team" and index [0] when they get a non-null array
        // (SandboxDT threw ArrayIndexOutOfBounds on our empty array).
        return null;
    }

    @Override
    public boolean isTeammate(String name) {
        // A robot is its own teammate (probe-measured on the old
        // engine); nobody else is, with no teams configured. The
        // name a robot passes is the one it observed (displayName);
        // accept the short form too.
        return name != null && (name.equals(displayName) || name.equals(this.name));
    }

    @Override
    public void broadcastMessage(Serializable message) throws IOException {
        throw new IOException("no teammates");
    }

    @Override
    public void sendMessage(String name, Serializable message) throws IOException {
        throw new IOException("no such teammate: " + name);
    }

    @Override
    public List<MessageEvent> getMessageEvents() {
        return new ArrayList<>(messageEvents);
    }

    // ------------------------------------------------------------------
    // JuniorRobot support
    // ------------------------------------------------------------------

    /** Sync a JuniorRobot's public fields after a turn. */
    void syncJuniorRobot() {
        if (robot instanceof JuniorRobot junior) {
            junior.syncFromPeer();
        }
    }
}
