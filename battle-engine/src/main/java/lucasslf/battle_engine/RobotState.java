package lucasslf.battle_engine;

import java.awt.Color;

/**
 * Mutable per-robot physics + command state, owned by the engine.
 * All fields are guarded by the engine's turn lock; robot threads
 * only touch them through {@link RobotHost} (the peer), which takes
 * the lock.
 *
 * <p>Headings are radians, 0 = north (+y), positive clockwise — the
 * Robocode convention. The public robot API exposes degrees.
 */
final class RobotState {

    // --- physics state ---
    double x;
    double y;
    double heading;       // body, radians
    double gunHeading;    // radians, absolute
    double radarHeading;  // radians, absolute
    double velocity;
    double energy;
    double gunHeat;
    boolean alive = true;

    /**
     * Turn (within the round) of this robot's last activity: firing
     * a bullet, or being involved in a bullet hit as shooter or
     * victim. Movement, turning, scanning and ramming do NOT count
     * (probed on the old engine — see BattleEngine). Reset each
     * round; the spawn turn (0) counts as active, so a robot that
     * never acts first drains on turn {@code inactivityTime + 1}.
     */
    long lastActivityTurn;

    // --- command state (set by the robot thread, applied by the engine) ---
    /** Signed distance left to move; 0 = no move in progress. */
    double moveRemaining;
    /** Signed radians left to turn the body. */
    double bodyTurnRemaining;
    /** Signed radians left to turn the gun. */
    double gunTurnRemaining;
    /** Signed radians left to turn the radar. */
    double radarTurnRemaining;
    /** Shots queued by fire()/setFire(); created by the engine, in host order, at the next turn. */
    final java.util.ArrayList<PendingFire> pendingFires = new java.util.ArrayList<>();

    /**
     * One queued shot: the power, and the gun heading the bullet
     * flies along. The heading is captured when the robot calls
     * fire() — for a fire from an onScannedRobot handler it is the
     * gun heading at the scan (the bearing to the target's centre),
     * not the heading after the turn's gun rotation; for any other
     * fire it is the gun heading at call time (which the gun keeps
     * until the next turn's movement, so it is also the heading at
     * creation). See RobotHost.queueFire.
     */
    record PendingFire(double power, double heading) {
    }
    /** stop()/setStop() latched until resume()/setResume(). */
    boolean stopped;
    /** rescan() requested: force a radar check this turn. */
    boolean rescanRequested;

    // --- robot preferences ---
    boolean adjustGunForBodyTurn;
    boolean adjustRadarForGunTurn;
    boolean adjustRadarForBodyTurn;
    double maxVelocity = robocode.Rules.MAX_VELOCITY;
    /** Max body turn rate in radians/turn; -1 = the Rules default. */
    double maxTurnRateRadians = -1;
    boolean interruptible = true;

    // --- cosmetics (no gameplay effect in slice 1) ---
    Color bodyColor;
    Color gunColor;
    Color radarColor;
    Color bulletColor;
    Color scanColor;

    /** Radar heading before this turn's rotation (for sweep detection). */
    double prevRadarHeading;

    /** Position before this turn's movement (for collision resolution). */
    double prevX;
    double prevY;

    void reset(double x, double y, double heading, double initialEnergy, double initialGunHeat) {
        this.x = x;
        this.y = y;
        this.heading = heading;
        this.gunHeading = heading;
        this.radarHeading = heading;
        this.velocity = 0;
        this.energy = initialEnergy;
        this.gunHeat = initialGunHeat;
        this.alive = true;
        this.lastActivityTurn = 0;
        this.moveRemaining = 0;
        this.bodyTurnRemaining = 0;
        this.gunTurnRemaining = 0;
        this.radarTurnRemaining = 0;
        this.pendingFires.clear();
        this.stopped = false;
        this.rescanRequested = false;
        this.prevX = x;
        this.prevY = y;
    }
}
