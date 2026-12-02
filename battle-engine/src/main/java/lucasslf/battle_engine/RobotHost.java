package lucasslf.battle_engine;

import java.awt.Color;
import java.awt.Graphics2D;
import java.io.File;
import java.io.IOException;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 * given config + seed. A robot that does not park within
 * {@code maxTurnWaitMillis} gets a skipped turn and the engine moves
 * on; this is the slice 1 per-turn time limit.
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
    final _RobotBase robot;
    final String name;
    final RobotState state = new RobotState();
    final ScoreKeeper score = new ScoreKeeper();

    private Thread thread;
    volatile boolean dead;
    volatile boolean done;

    /** Parked accounting, guarded by {@link BattleEngine#lock}. */
    boolean parked;
    long parkedTurn = -1;

    /** Queued events, guarded by the engine lock. */
    private final List<Event> pendingEvents = new ArrayList<>();
    /** Events dispatched on the most recent wake (for getAllEvents). */
    private volatile List<Event> lastTurnEvents = List.of();

    /**
     * Gun heading (radians, absolute) to use for a bullet fired
     * while dispatching a ScannedRobotEvent, or null outside such a
     * dispatch. It is the bearing to the scanned target's centre at
     * scan time (this robot's body heading plus the event's relative
     * bearing). The old engine fires a scan-triggered shot with the
     * gun on the target — measured slice 6 (snapshot batch, 50,286
     * bullets: aim error mean 0.02 deg, median 0.00) — because the
     * handler runs while the radar is on the target. This engine
     * dispatches events only after the turn, by which time the gun
     * has swept ~5 deg past the target, so a fire() from the handler
     * must use the scan-time heading or every scan-triggered shot
     * flies ~5 deg off (hit rate 0.21 vs the old engine's 0.42).
     * Fires from any other handler use the gun heading at call time.
     * JuniorRobots do not get this: they poll the scanned event and
     * fire later from run(), outside any dispatch.
     */
    private Double scanFireHeading;

    private final List<Condition> customEvents = new ArrayList<>();
    private final Map<String, Integer> eventPriorities = new HashMap<>();
    private final Map<String, String> debugProperties = new HashMap<>();
    private final List<MessageEvent> messageEvents = new ArrayList<>();
    private File dataDirectory;

    /** Last robot that damaged this one, and how (bullet/ram/wall/self). */
    String lastDamager;
    String lastDamageKind;

    RobotHost(BattleEngine engine, _RobotBase robot, String name) {
        this.engine = engine;
        this.robot = robot;
        this.name = name;
    }

    // ------------------------------------------------------------------
    // Thread lifecycle
    // ------------------------------------------------------------------

    void startRound() {
        dead = false;
        done = false;
        thread = new Thread(this::runRobotThread, "robot-" + name + "-round-" + engine.round);
        thread.setDaemon(true);
        thread.start();
    }

    private void runRobotThread() {
        try {
            robot.run();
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
                toDispatch = drainPendingEventsLocked();
            }
            dispatchEvents(toDispatch);
        }
    }

    /** True when this host counts as parked for the engine's current turn. */
    boolean parkedForCurrentTurn() {
        return done || dead || (parked && parkedTurn == engine.turn);
    }

    /** Queue an event for this robot (called by the engine, under the lock). */
    void queueEvent(Event event) {
        event.setTime(engine.eventTime());
        pendingEvents.add(event);
    }

    /** Queue an event with an explicit time (skipped turns only). */
    void queueEventAt(Event event, long time) {
        event.setTime(time);
        pendingEvents.add(event);
    }

    private List<Event> drainPendingEventsLocked() {
        if (pendingEvents.isEmpty()) {
            return List.of();
        }
        List<Event> events = new ArrayList<>(pendingEvents);
        pendingEvents.clear();
        events.sort(null); // Event.compareTo: time, then priority desc
        lastTurnEvents = List.copyOf(events);
        return events;
    }

    /** Dispatch events on the robot thread (outside the turn lock). */
    private void dispatchEvents(List<Event> events) {
        for (Event event : events) {
            if (event instanceof ScannedRobotEvent e) {
                // The body heading has not changed since the scan
                // (the scan runs after the turn's movement and the
                // dispatch before the next turn's), so body heading
                // plus the event's relative bearing is the absolute
                // bearing to the target's centre at scan time. Read
                // under the lock: the engine is waiting, not moving.
                double bodyHeading;
                synchronized (engine.lock) {
                    bodyHeading = state.heading;
                }
                scanFireHeading = BattleEngine.normalizeAngle(
                        bodyHeading + e.getBearingRadians());
                try {
                    dispatchEvent(robot, event);
                } finally {
                    scanFireHeading = null;
                }
            } else {
                dispatchEvent(robot, event);
            }
        }
        checkCustomEvents();
    }

    private void checkCustomEvents() {
        if (customEvents.isEmpty()) {
            return;
        }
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
                // Custom events exist only on AdvancedRobot; a plain
                // Robot never registers conditions.
                if (robot instanceof AdvancedRobot adv) {
                    adv.onCustomEvent(event);
                }
            }
        }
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
        return name;
    }

    @Override
    public long getTime() {
        return engine.turn;
    }

    @Override
    public double getEnergy() {
        synchronized (engine.lock) {
            return state.energy;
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
            return state.gunHeat;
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

    @Override
    public void move(double distance) {
        synchronized (engine.lock) {
            state.moveRemaining = distance;
        }
        awaitCondition(() -> state.moveRemaining == 0);
    }

    @Override
    public void turnBody(double radians) {
        synchronized (engine.lock) {
            state.bodyTurnRemaining += radians;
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
        synchronized (engine.lock) {
            state.gunTurnRemaining += radians;
        }
        awaitCondition(() -> state.gunTurnRemaining == 0);
        if (radians != 0) {
            execute();
        }
    }

    @Override
    public void turnRadar(double radians) {
        synchronized (engine.lock) {
            state.radarTurnRemaining += radians;
        }
        awaitCondition(() -> state.radarTurnRemaining == 0);
    }

    @Override
    public void turnAndMove(double turnRadians, double distance) {
        synchronized (engine.lock) {
            state.bodyTurnRemaining += turnRadians;
            state.moveRemaining = distance;
        }
        awaitCondition(() -> state.bodyTurnRemaining == 0 && state.moveRemaining == 0);
    }

    @Override
    public void execute() {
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

    @Override
    public void waitFor(Condition condition) {
        awaitCondition(() -> {
            try {
                return condition.test();
            } catch (Throwable t) {
                return true;
            }
        });
    }

    // ------------------------------------------------------------------
    // Peer: firing
    // ------------------------------------------------------------------

    @Override
    public Bullet fire(double power) {
        return queueFire(power);
    }

    @Override
    public Bullet setFire(double power) {
        return queueFire(power);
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
     */
    private Bullet queueFire(double power) {
        if (power < robocode.Rules.MIN_BULLET_POWER || power > robocode.Rules.MAX_BULLET_POWER) {
            return null;
        }
        synchronized (engine.lock) {
            // Capture the bullet heading now: for a fire from an
            // onScannedRobot handler it is the scan-time bearing to
            // the target (see scanFireHeading); otherwise the gun
            // heading at call time, which the gun keeps until the
            // next turn's movement.
            double heading = scanFireHeading != null ? scanFireHeading : state.gunHeading;
            state.pendingFires.add(new RobotState.PendingFire(power, heading));
            return new Bullet(state.x, state.y, heading, power, name, null, true, -1);
        }
    }

    // ------------------------------------------------------------------
    // Peer: stop / resume / adjust
    // ------------------------------------------------------------------

    @Override
    public void stop(boolean overwrite) {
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
        synchronized (engine.lock) {
            state.adjustGunForBodyTurn = independent;
        }
    }

    @Override
    public void setAdjustRadarForGunTurn(boolean independent) {
        synchronized (engine.lock) {
            state.adjustRadarForGunTurn = independent;
        }
    }

    @Override
    public void setAdjustRadarForBodyTurn(boolean independent) {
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
        synchronized (engine.lock) {
            state.maxTurnRateRadians = Math.toRadians(degreesPerTurn);
        }
    }

    @Override
    public void setMaxVelocity(double velocity) {
        synchronized (engine.lock) {
            state.maxVelocity = Math.min(velocity, robocode.Rules.MAX_VELOCITY);
        }
    }

    @Override
    public void setInterruptible(boolean interruptible) {
        // Slice 1: events dispatch at turn boundaries and never
        // interrupt a blocking call, so the flag is stored but has
        // no effect yet.
        state.interruptible = interruptible;
    }

    // ------------------------------------------------------------------
    // Peer: set* (non-blocking) commands
    // ------------------------------------------------------------------

    @Override
    public void setMove(double distance) {
        synchronized (engine.lock) {
            state.moveRemaining = distance;
        }
    }

    @Override
    public void setTurnBody(double radians) {
        synchronized (engine.lock) {
            state.bodyTurnRemaining += radians;
        }
    }

    @Override
    public void setTurnGun(double radians) {
        synchronized (engine.lock) {
            state.gunTurnRemaining += radians;
        }
    }

    @Override
    public void setTurnRadar(double radians) {
        synchronized (engine.lock) {
            state.radarTurnRemaining += radians;
        }
    }

    @Override
    public void rescan() {
        synchronized (engine.lock) {
            state.rescanRequested = true;
        }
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
        return null; // headless engine: no painting
    }

    @Override
    public void setDebugProperty(String key, String value) {
        synchronized (engine.lock) {
            debugProperties.put(key, value);
        }
    }

    // ------------------------------------------------------------------
    // Peer: events, priorities, custom events
    // ------------------------------------------------------------------

    @Override
    public List<Event> getAllEvents() {
        return new ArrayList<>(lastTurnEvents);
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
        for (Event event : lastTurnEvents) {
            if (type.isInstance(event)) {
                result.add(type.cast(event));
            }
        }
        return result;
    }

    @Override
    public void setEventPriority(String eventClass, int priority) {
        synchronized (engine.lock) {
            eventPriorities.put(eventClass, priority);
        }
    }

    @Override
    public int getEventPriority(String eventClass) {
        Integer custom = eventPriorities.get(eventClass);
        if (custom != null) {
            return custom;
        }
        return defaultEventPriority(eventClass);
    }

    /** Robocode's default priorities, read off the 1.9.3.9 event classes. */
    static int defaultEventPriority(String eventClass) {
        return switch (eventClass) {
            case "ScannedRobotEvent" -> 10;
            case "HitByBulletEvent" -> 20;
            case "HitWallEvent" -> 30;
            case "HitRobotEvent" -> 40;
            case "BulletHitEvent" -> 50;
            case "BulletHitBulletEvent" -> 55;
            case "BulletMissedEvent" -> 60;
            case "RobotDeathEvent" -> 70;
            case "CustomEvent" -> 80;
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
        synchronized (engine.lock) {
            customEvents.add(condition);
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
                    "battle-engine" + File.separator + engine.battleId + File.separator + name);
            dir.mkdirs();
            dataDirectory = dir;
        }
        return dataDirectory;
    }

    @Override
    public File getDataFile(String filename) {
        return new File(getDataDirectory(), filename);
    }

    @Override
    public long getDataQuotaAvailable() {
        return 200_000; // Robocode's default quota; not enforced in slice 1.
    }

    // ------------------------------------------------------------------
    // Peer: teams (no teams configured in this system — slice 1)
    // ------------------------------------------------------------------

    @Override
    public String[] getTeammates() {
        return new String[0];
    }

    @Override
    public boolean isTeammate(String name) {
        return false;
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
