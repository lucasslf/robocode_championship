package lucasslf.battle_engine;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import lucasslf.battle_engine.recording.RecordingWriter;
import robocode.BattleEndedEvent;
import robocode.Bullet;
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
 *   <li>Robots move: velocity, body/gun/radar turns, walls.</li>
 *   <li>Bullets move; bullet-robot and bullet-wall collisions.</li>
 *   <li>Robot-robot collisions.</li>
 *   <li>Radar sweeps generate scan events.</li>
 *   <li>Gun heat cools; deaths resolve; status events queue.</li>
 *   <li>The turn is recorded.</li>
 * </ol>
 *
 * <h2>Determinism</h2>
 * Start positions and headings come from a {@link Random} seeded
 * from the config; the turn gate (see {@link RobotHost}) makes the
 * turn order independent of thread scheduling. Same config + seed +
 * robots = same battle (robots that use their own randomness, e.g.
 * {@code Math.random()} or {@code Utils.getRandom()}, are outside
 * the engine's control, exactly as in Robocode).
 *
 * <h2>Physics (slice 2)</h2>
 * Standard Robocode formulas (see {@link Rules}), measured on the
 * real 1.9.3.9 engine with probe robots (see
 * {@code reference-battles/probe/README.md}): the smooth
 * deceleration profile ({@link MovementPhysics}), the body turn rate
 * computed from the velocity at the start of the turn, and the fixed
 * {@code robotSize/2} wall margin. The remaining slice-1
 * approximation is the bullet-hit circle (radius
 * {@code robotSize/2}) instead of Robocode's bounding-box check —
 * slice 4.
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
    private final Random random;
    private int nextBulletId = 1;
    private int totalTurns;

    public BattleEngine(UUID battleId, BattleConfig config, RecordingWriter recording) {
        this.battleId = battleId;
        this.config = config;
        this.recording = recording;
        this.random = config.newRandom();
    }

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /**
     * Runs a full battle and returns one {@link BattleResult} per
     * robot, in spec order. The recording is written as the battle
     * runs.
     */
    public List<BattleResult> runBattle(List<RobotSpec> specs) throws IOException {
        loadRobots(specs);
        writeBattleStarted();
        for (int r = 1; r <= config.rounds(); r++) {
            runRound(r);
        }
        List<BattleResult> results = finishBattle();
        writeBattleEnded(results);
        return results;
    }

    // ------------------------------------------------------------------
    // Setup
    // ------------------------------------------------------------------

    private void loadRobots(List<RobotSpec> specs) throws IOException {
        for (RobotSpec spec : specs) {
            _RobotHostEntry entry;
            if (spec.jar != null) {
                RobotLoader.LoadedRobot loaded = RobotLoader.load(spec.jar);
                entry = new _RobotHostEntry(loaded.name(), loaded.robot());
            } else {
                entry = new _RobotHostEntry(spec.name, spec.instance);
            }
            RobotHost host = new RobotHost(this, entry.robot(), entry.name());
            host.robot.setPeer(host);
            host.robot.setOut(System.out);
            hosts.add(host);
        }
        if (hosts.size() < 1) {
            throw new IllegalArgumentException("a battle needs at least 1 robot");
        }
    }

    private record _RobotHostEntry(String name, robocode._RobotBase robot) {
    }

    // ------------------------------------------------------------------
    // Rounds
    // ------------------------------------------------------------------

    private void runRound(int roundNum) throws IOException {
        round = roundNum;
        turn = 0;
        roundActive = true;
        bullets.clear();
        for (RobotHost host : hosts) {
            host.score.resetRound();
            resetRobot(host);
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
                if (aliveCount() <= 1 || turn >= config.maxTurnsPerRound()) {
                    endRoundLocked();
                }
            }
        }
        for (RobotHost host : hosts) {
            host.joinRound();
        }
    }

    /** Seeded start position and heading; same seed = same setup. */
    private void resetRobot(RobotHost host) {
        double margin = config.robotSize();
        double x = margin + random.nextDouble() * (config.battlefieldWidth() - 2 * margin);
        double y = margin + random.nextDouble() * (config.battlefieldHeight() - 2 * margin);
        double heading = random.nextDouble() * 2 * Math.PI;
        host.state.reset(x, y, heading, config.initialEnergy());
        host.state.prevRadarHeading = heading;
        host.dead = false;
        host.done = false;
        host.lastDamager = null;
        host.lastDamageKind = null;
    }

    /** Waits until every live, non-done robot is parked for this turn. */
    private void waitForAllParkedLocked() {
        long deadline = System.currentTimeMillis() + config.maxTurnWaitMillis();
        while (true) {
            boolean allParked = true;
            for (RobotHost host : hosts) {
                if (!host.state.alive || host.done) {
                    continue;
                }
                if (!host.parkedForCurrentTurn()) {
                    allParked = false;
                    break;
                }
            }
            if (allParked) {
                return;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                // Per-turn time limit: skipped turn for the stragglers.
                for (RobotHost host : hosts) {
                    if (host.state.alive && !host.done && !host.parkedForCurrentTurn()) {
                        host.queueEvent(new SkippedTurnEvent(turn));
                        recordSkippedTurn(host);
                    }
                }
                return;
            }
            try {
                lock.wait(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** One turn of physics, events and recording. Caller holds the lock. */
    private void applyTurnLocked() {
        // 1. Pending fires (fire() and setFire()), in host order.
        // Queued by the robot threads, created here — never by the
        // robots themselves — so shot order is deterministic.
        for (RobotHost host : hosts) {
            if (!host.state.alive) {
                host.state.pendingFires.clear();
                continue;
            }
            for (double power : host.state.pendingFires) {
                fireBullet(host, power);
            }
            host.state.pendingFires.clear();
        }
        // 2. Movement.
        for (RobotHost host : hosts) {
            if (host.state.alive) {
                updateMovement(host);
            }
        }
        // 3. Bullets.
        moveBullets();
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
        totalTurns++;
        turn++;
        // Wake the parked robots: they dispatch their events, run
        // their code and park again for the new turn. (The engine
        // holds the lock here, so they only proceed once it waits
        // for the next turn — no missed wakeups.)
        lock.notifyAll();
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
            winner.score.scoreFirst();
            winner.queueEvent(new WinEvent());
        }
        for (RobotHost host : hosts) {
            if (host.state.alive) {
                host.queueEvent(new RoundEndedEvent(round, (int) turn, totalTurns));
            }
        }
        recordRoundEnded(winner == null ? null : winner.name);
        lock.notifyAll();
    }

    private List<BattleResult> finishBattle() {
        List<RobotHost> ranked = new ArrayList<>(hosts);
        ranked.sort(Comparator.comparingDouble((RobotHost h) -> h.score.totalScore()).reversed());
        List<BattleResult> results = new ArrayList<>();
        for (int i = 0; i < ranked.size(); i++) {
            RobotHost host = ranked.get(i);
            robocode.BattleResults battleResults = host.score.toBattleResults(host.name, i + 1);
            host.queueEvent(new BattleEndedEvent(false, battleResults));
            results.add(host.score.toBattleResult(battleId, host.name));
        }
        // Keep result order in spec order for the caller.
        results.sort(Comparator.comparingInt(r -> indexOf(r.robotName())));
        return results;
    }

    private int indexOf(String name) {
        for (int i = 0; i < hosts.size(); i++) {
            if (hosts.get(i).name.equals(name)) {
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
    Bullet fireBullet(RobotHost host, double power) {
        RobotState s = host.state;
        if (!s.alive) {
            return null;
        }
        if (power < Rules.MIN_BULLET_POWER || power > Rules.MAX_BULLET_POWER) {
            return null;
        }
        if (s.gunHeat > 0 || s.energy < power) {
            return null;
        }
        s.energy -= power;
        s.gunHeat = Rules.getGunHeat(power);
        double muzzle = config.robotSize() / 2;
        double bx = s.x + Math.sin(s.gunHeading) * muzzle;
        double by = s.y + Math.cos(s.gunHeading) * muzzle;
        BulletState bullet = new BulletState(nextBulletId++, host.name, power,
                Rules.getBulletSpeed(power), bx, by, s.gunHeading);
        bullets.add(bullet);
        recordShot(host, bullet);
        return bullet.toBullet(null);
    }

    // ------------------------------------------------------------------
    // Movement (caller holds the lock)
    // ------------------------------------------------------------------

    private void updateMovement(RobotHost host) {
        RobotState s = host.state;
        s.prevRadarHeading = s.radarHeading;

        // The body turn rate for this turn uses the velocity at the
        // START of the turn, before this turn's velocity update
        // (measured on the old engine: a robot accelerating from rest
        // while turning turns 10 degrees on the first turn, and a
        // robot whose move completes still turns at the rate of its
        // last movement velocity that turn).
        double turnRateVelocity = s.velocity;

        // Velocity from the smooth deceleration profile (slice 2):
        // the largest velocity that still stops exactly at the
        // destination. A stopped robot (or one with no move) coasts
        // to a halt; the remaining distance is preserved while
        // stopped, so resume() continues the move.
        double remaining = s.stopped ? 0 : s.moveRemaining;
        s.velocity = MovementPhysics.nextVelocity(s.velocity, remaining, s.maxVelocity);

        // Body turn, limited by speed (and by setMaxTurnRate).
        double maxTurn = Rules.getTurnRateRadians(Math.abs(turnRateVelocity));
        if (s.maxTurnRateRadians > 0) {
            maxTurn = Math.min(maxTurn, s.maxTurnRateRadians);
        }
        double bodyTurn = clamp(s.bodyTurnRemaining, -maxTurn, maxTurn);
        s.heading = normalizeAngle(s.heading + bodyTurn);
        s.bodyTurnRemaining -= bodyTurn;
        if (!s.adjustGunForBodyTurn) {
            s.gunHeading = normalizeAngle(s.gunHeading + bodyTurn);
        }
        if (!s.adjustRadarForBodyTurn) {
            s.radarHeading = normalizeAngle(s.radarHeading + bodyTurn);
        }

        // Gun turn.
        double gunTurn = clamp(s.gunTurnRemaining, -Rules.GUN_TURN_RATE_RADIANS, Rules.GUN_TURN_RATE_RADIANS);
        s.gunHeading = normalizeAngle(s.gunHeading + gunTurn);
        s.gunTurnRemaining -= gunTurn;
        if (!s.adjustRadarForGunTurn) {
            s.radarHeading = normalizeAngle(s.radarHeading + gunTurn);
        }

        // Radar turn.
        double radarTurn = clamp(s.radarTurnRemaining, -Rules.RADAR_TURN_RATE_RADIANS, Rules.RADAR_TURN_RATE_RADIANS);
        s.radarHeading = normalizeAngle(s.radarHeading + radarTurn);
        s.radarTurnRemaining -= radarTurn;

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

        // Position. The step is clamped to the remaining distance so
        // a move stops exactly at its target; with the slice-2
        // deceleration profile the velocity already guarantees this
        // in the normal case, and the clamp only bites when a move
        // is re-tasked mid-move to a much shorter distance.
        double step = s.velocity;
        if (s.moveRemaining != 0 && Math.signum(step) == Math.signum(s.moveRemaining)) {
            step = Math.min(Math.abs(step), Math.abs(s.moveRemaining)) * Math.signum(step);
        }
        double newX = s.x + Math.sin(s.heading) * step;
        double newY = s.y + Math.cos(s.heading) * step;

        // Walls: clamp to the arena, damage, stop the move. The
        // margin is a fixed robotSize/2 regardless of heading
        // (measured on the old engine: a robot at heading 45 stops
        // at the same 18 px margin as heading 0).
        double r = config.robotSize() / 2;
        double clampedX = clamp(newX, r, config.battlefieldWidth() - r);
        double clampedY = clamp(newY, r, config.battlefieldHeight() - r);
        if (clampedX != newX || clampedY != newY) {
            double wallDamage = Rules.getWallHitDamage(Math.abs(s.velocity));
            double wallBearing = wallBearing(s, newX, newY, clampedX, clampedY);
            s.x = clampedX;
            s.y = clampedY;
            s.velocity = 0;
            s.moveRemaining = 0;
            if (wallDamage > 0) {
                host.queueEvent(new HitWallEvent(wallBearing));
                recordWallHit(host, wallDamage);
                damageRobot(host, wallDamage, null, "wall");
            }
            return;
        }
        s.x = newX;
        s.y = newY;

        // Consume the remaining distance.
        if (s.moveRemaining != 0 && step != 0 && Math.signum(step) == Math.signum(s.moveRemaining)) {
            s.moveRemaining -= Math.abs(step);
            if (Math.abs(s.moveRemaining) < 1e-9) {
                s.moveRemaining = 0;
                s.velocity = 0;
            }
        }
    }

    /** Bearing of the wall hit, relative to the robot's heading. */
    private double wallBearing(RobotState s, double newX, double newY, double clampedX, double clampedY) {
        double dx = 0;
        double dy = 0;
        if (clampedX != newX) {
            dx = newX > clampedX ? 1 : -1;
        } else if (clampedY != newY) {
            dy = newY > clampedY ? 1 : -1;
        }
        return normalizeRelative(Math.atan2(dx, dy) - s.heading);
    }

    // ------------------------------------------------------------------
    // Bullets (caller holds the lock)
    // ------------------------------------------------------------------

    private void moveBullets() {
        double radius = config.robotSize() / 2;
        for (BulletState bullet : List.copyOf(bullets)) {
            if (!bullet.active) {
                continue;
            }
            bullet.x += Math.sin(bullet.heading) * bullet.speed;
            bullet.y += Math.cos(bullet.heading) * bullet.speed;
            if (bullet.x < 0 || bullet.x > config.battlefieldWidth()
                    || bullet.y < 0 || bullet.y > config.battlefieldHeight()) {
                bullet.active = false;
                RobotHost owner = hostByName(bullet.owner);
                if (owner != null) {
                    owner.queueEvent(new BulletMissedEvent(bullet.toBullet(null)));
                }
                recordBulletMissed(bullet);
                continue;
            }
            for (RobotHost target : hosts) {
                if (!target.state.alive || target.name.equals(bullet.owner)) {
                    continue;
                }
                double d = Math.hypot(bullet.x - target.state.x, bullet.y - target.state.y);
                if (d <= radius) {
                    bullet.active = false;
                    double damage = Rules.getBulletDamage(bullet.power);
                    RobotHost owner = hostByName(bullet.owner);
                    // Score first: the kill bonus is computed from the
                    // per-round damage map, which must include this hit.
                    if (owner != null) {
                        owner.score.scoreBulletDamage(target.name, damage);
                        owner.state.energy = Math.min(100, owner.state.energy + Rules.getBulletHitBonus(bullet.power));
                    }
                    damageRobot(target, damage, owner, "bullet");
                    // Events carry post-damage energy.
                    if (owner != null) {
                        owner.queueEvent(new BulletHitEvent(target.name, target.state.energy, bullet.toBullet(target.name)));
                    }
                    target.queueEvent(new HitByBulletEvent(
                            normalizeRelative(bullet.heading - target.state.heading), bullet.toBullet(target.name)));
                    recordBulletHit(bullet, target, damage);
                    break;
                }
            }
        }
        bullets.removeIf(b -> !b.active);
    }

    // ------------------------------------------------------------------
    // Robot-robot collisions (caller holds the lock)
    // ------------------------------------------------------------------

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
                // Separate so they just touch, along the line of centers.
                double push = (minDist - dist) / 2;
                double nx = dx / dist;
                double ny = dy / dist;
                a.state.x -= nx * push;
                a.state.y -= ny * push;
                b.state.x += nx * push;
                b.state.y += ny * push;
                // Who is the rammer: whoever moves toward the other.
                boolean aRams = movingToward(a, b);
                boolean bRams = movingToward(b, a);
                // Score first: the ram kill bonus is computed from the
                // per-round damage map, which must include this hit.
                if (aRams) {
                    a.score.scoreRamDamage(b.name);
                }
                if (bRams) {
                    b.score.scoreRamDamage(a.name);
                }
                damageRobot(a, Rules.ROBOT_HIT_DAMAGE, bRams ? b : null, "ram");
                damageRobot(b, Rules.ROBOT_HIT_DAMAGE, aRams ? a : null, "ram");
                // Events carry post-damage energy.
                double bearingA = normalizeRelative(Math.atan2(dx, dy) - a.state.heading);
                double bearingB = normalizeRelative(Math.atan2(-dx, -dy) - b.state.heading);
                a.queueEvent(new HitRobotEvent(b.name, bearingA, b.state.energy, aRams));
                b.queueEvent(new HitRobotEvent(a.name, bearingB, a.state.energy, bRams));
                recordRobotHit(a, b, aRams, bRams);
                a.state.velocity = 0;
                b.state.velocity = 0;
            }
        }
    }

    private boolean movingToward(RobotHost mover, RobotHost other) {
        if (mover.state.velocity == 0) {
            return false;
        }
        double dx = other.state.x - mover.state.x;
        double dy = other.state.y - mover.state.y;
        double dot = Math.sin(mover.state.heading) * dx + Math.cos(mover.state.heading) * dy;
        return Math.signum(dot) == Math.signum(mover.state.velocity);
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
     *   <li>{@code scan()} / {@code rescan()} forces the check to run
     *       even with the radar frozen: then a scan fires whenever the
     *       radar's current heading lies inside the target's angular
     *       span. Measured on the old engine, a frozen radar with
     *       {@code scan()} every turn fires on about every other
     *       in-beam turn (an internal flag-timing quirk); this engine
     *       fires every in-beam turn instead, which is the documented
     *       behaviour of the API.</li>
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
                    }
                    if (!scanned && s.rescanRequested) {
                        scanned = radarHeadingInTargetSpan(s, other.state);
                    }
                }
                if (scanned) {
                    double bearingTo = Math.atan2(dx, dy);
                    double bearing = normalizeRelative(bearingTo - s.heading);
                    host.queueEvent(new ScannedRobotEvent(other.name, other.state.energy,
                            bearing, dist, other.state.heading, other.state.velocity));
                    recordScan(host, other, dist);
                }
            }
            s.rescanRequested = false;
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
        victim.state.energy -= amount;
        if (damager != null) {
            victim.lastDamager = damager.name;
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
        int rank = aliveCount() + 1; // 2nd in a 2-robot battle
        if (rank == 2) {
            victim.score.scoreSecond();
        } else if (rank == 3) {
            victim.score.scoreThird();
        }
        if (damager != null && damager.state.alive) {
            if ("bullet".equals(kind)) {
                damager.score.scoreBulletKill(victim.name);
            } else if ("ram".equals(kind)) {
                damager.score.scoreRamKill(victim.name);
            }
        }
        victim.queueEvent(new DeathEvent());
        for (RobotHost other : hosts) {
            if (other != victim && other.state.alive) {
                other.queueEvent(new RobotDeathEvent(victim.name));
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

    private RobotHost hostByName(String name) {
        for (RobotHost host : hosts) {
            if (host.name.equals(name)) {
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
                config.rounds(), round, turn);
    }

    void recordRobotError(RobotHost host, Throwable t) {
        System.err.println("Robot " + host.name + " failed: " + t);
        t.printStackTrace(System.err);
        try {
            recording.writeEvent("{\"type\":\"robot_error\",\"battleId\":" + Json.string(battleId.toString())
                    + ",\"round\":" + round + ",\"turn\":" + turn
                    + ",\"robot\":" + Json.string(host.name)
                    + ",\"error\":" + Json.string(String.valueOf(t)) + "}");
        } catch (IOException e) {
            // Recording is best-effort on the error path.
        }
    }

    // ------------------------------------------------------------------
    // Recording
    // ------------------------------------------------------------------

    private void writeBattleStarted() throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"type\":\"battle_started\",\"battleId\":").append(Json.string(battleId.toString()));
        sb.append(",\"config\":").append(config.toJson());
        sb.append(",\"participants\":[");
        for (int i = 0; i < hosts.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(Json.string(hosts.get(i).name));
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
                sb.append("{\"name\":").append(Json.string(host.name));
                sb.append(",\"alive\":").append(s.alive);
                sb.append(",\"x\":").append(Json.number(s.x));
                sb.append(",\"y\":").append(Json.number(s.y));
                sb.append(",\"heading\":").append(Json.number(Math.toDegrees(s.heading)));
                sb.append(",\"gunHeading\":").append(Json.number(Math.toDegrees(s.gunHeading)));
                sb.append(",\"radarHeading\":").append(Json.number(Math.toDegrees(s.radarHeading)));
                sb.append(",\"velocity\":").append(Json.number(s.velocity));
                sb.append(",\"energy\":").append(Json.number(s.energy));
                sb.append(",\"gunHeat\":").append(Json.number(s.gunHeat));
                sb.append(",\"score\":").append(Json.number(host.score.totalScore()));
                sb.append('}');
            }
            sb.append("],\"bullets\":[");
            for (int i = 0; i < bullets.size(); i++) {
                BulletState b = bullets.get(i);
                if (i > 0) {
                    sb.append(',');
                }
                sb.append("{\"owner\":").append(Json.string(b.owner));
                sb.append(",\"x\":").append(Json.number(b.x));
                sb.append(",\"y\":").append(Json.number(b.y));
                sb.append(",\"heading\":").append(Json.number(Math.toDegrees(b.heading)));
                sb.append(",\"power\":").append(Json.number(b.power));
                sb.append('}');
            }
            sb.append("]}");
            recording.writeEvent(sb.toString());
        } catch (IOException e) {
            throw new RuntimeException("recording failed", e);
        }
    }

    private void recordShot(RobotHost host, BulletState bullet) {
        writeEventOrThrow("{\"type\":\"shot\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"robot\":" + Json.string(host.name)
                + ",\"power\":" + Json.number(bullet.power)
                + ",\"x\":" + Json.number(bullet.x)
                + ",\"y\":" + Json.number(bullet.y)
                + ",\"heading\":" + Json.number(Math.toDegrees(bullet.heading)) + "}");
    }

    private void recordBulletHit(BulletState bullet, RobotHost victim, double damage) {
        writeEventOrThrow("{\"type\":\"bullet_hit\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"shooter\":" + Json.string(bullet.owner)
                + ",\"victim\":" + Json.string(victim.name)
                + ",\"damage\":" + Json.number(damage)
                + ",\"victimEnergy\":" + Json.number(victim.state.energy) + "}");
    }

    private void recordBulletMissed(BulletState bullet) {
        writeEventOrThrow("{\"type\":\"bullet_missed\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"shooter\":" + Json.string(bullet.owner) + "}");
    }

    private void recordScan(RobotHost scanner, RobotHost target, double distance) {
        writeEventOrThrow("{\"type\":\"scan\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"scanner\":" + Json.string(scanner.name)
                + ",\"target\":" + Json.string(target.name)
                + ",\"distance\":" + Json.number(distance) + "}");
    }

    private void recordRobotHit(RobotHost a, RobotHost b, boolean aRams, boolean bRams) {
        writeEventOrThrow("{\"type\":\"robot_hit\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"robotA\":" + Json.string(a.name)
                + ",\"robotB\":" + Json.string(b.name)
                + ",\"aRams\":" + aRams + ",\"bRams\":" + bRams + "}");
    }

    private void recordWallHit(RobotHost host, double damage) {
        writeEventOrThrow("{\"type\":\"wall_hit\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"robot\":" + Json.string(host.name)
                + ",\"damage\":" + Json.number(damage) + "}");
    }

    private void recordDeath(RobotHost victim, RobotHost killer, String kind) {
        writeEventOrThrow("{\"type\":\"death\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"robot\":" + Json.string(victim.name)
                + ",\"killer\":" + (killer == null ? "null" : Json.string(killer.name))
                + ",\"cause\":" + Json.string(kind) + "}");
    }

    private void recordSkippedTurn(RobotHost host) {
        writeEventOrThrow("{\"type\":\"skipped_turn\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turn\":" + turn
                + ",\"robot\":" + Json.string(host.name) + "}");
    }

    private void recordRoundEnded(String winner) {
        writeEventOrThrow("{\"type\":\"round_ended\",\"battleId\":" + Json.string(battleId.toString())
                + ",\"round\":" + round + ",\"turns\":" + turn
                + ",\"winner\":" + (winner == null ? "null" : Json.string(winner)) + "}");
    }

    private void writeBattleEnded(List<BattleResult> results) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"type\":\"battle_ended\",\"battleId\":").append(Json.string(battleId.toString()));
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
