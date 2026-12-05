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

    // --- command state (set by the robot thread, applied by the engine) ---
    /** Signed distance left to move; 0 = no move in progress. */
    double moveRemaining;
    /**
     * Over-driving: stopping distance exceeds the remaining
     * distance, so the robot will overshoot; once velocity reaches
     * 0 the remaining distance is zeroed and the move is finished
     * (probe-measured pass 4: setAhead(0) at velocity -8 leaves
     * remaining +12, zeroed on the turn velocity reaches 0).
     */
    boolean overDrive;
    /** Signed radians left to turn the body. */
    double bodyTurnRemaining;
    /** Signed radians left to turn the gun. */
    double gunTurnRemaining;
    /** Signed radians left to turn the radar. */
    double radarTurnRemaining;
    /** Shots queued by fire()/setFire(); created by the engine, in host order, at the next turn. */
    final java.util.ArrayList<PendingFire> pendingFires = new java.util.ArrayList<>();

    /**
     * One queued shot: the power, and the heading the bullet flies
     * along — or null, meaning "the gun heading at creation time".
     * fire() passes a heading: the scan-time bearing to the target
     * for a fire from an onScannedRobot handler, else the gun
     * heading at call time (the old engine creates a fire() bullet
     * immediately, so it flies along the gun heading when fire()
     * was called — slice 6: ScanFireRobot's gun is on the target
     * when it scans and fires, aim error 0.02 degrees). setFire()
     * passes null: the old engine creates the bullet after the
     * turn's movement, so the gun has turned one turn toward the
     * aim when the bullet is created — a lead aimed in the scan
     * handler is honored. An earlier version captured the heading
     * at fire() time for both, and for handler fires forced the
     * scan-time bearing to the target's centre — that discarded
     * the lead for setFire() and made lead-aiming bots miss
     * systematically: probe-proven by LeadProbe, which aims
     * direct+30 degrees and fires from the handler — on the old
     * engine it scores 0 (its bullets fly off-target and miss a
     * stationary target every round), while this engine dealt 500
     * bullet damage (every bullet flew direct, offset +0.0
     * degrees). See RobotHost.queueFire and
     * BattleEngine.applyTurnLocked step 3.
     */
    record PendingFire(double power, Double heading, robocode.Bullet bullet) {
    }
    /** stop()/setStop() latched until resume()/setResume(). */
    boolean stopped;
    /**
     * Scan flag: force a radar check this turn even with a frozen
     * radar. Set by rescan() and by a satisfied wait condition
     * (probe-proven 2026-12-02, pass 3: an already-true waitFor
     * ticks a turn and scans during that tick).
     */
    boolean rescanRequested;
    /**
     * The robot moved or turned (body, gun or radar) this turn:
     * the old engine sets the scan flag then too, so a frozen
     * radar still scans while the gun turns (probe-proven
     * 2026-12-02, pass 3). Cleared after the scan phase.
     */
    boolean movedOrTurned;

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
        this.moveRemaining = 0;
        this.overDrive = false;
        this.bodyTurnRemaining = 0;
        this.gunTurnRemaining = 0;
        this.radarTurnRemaining = 0;
        this.pendingFires.clear();
        this.stopped = false;
        this.rescanRequested = false;
        this.movedOrTurned = false;
        this.prevX = x;
        this.prevY = y;
        // Fresh instance each round: colors do not persist unless
        // the robot re-sets them (F10).
        this.bodyColor = null;
        this.gunColor = null;
        this.radarColor = null;
        this.bulletColor = null;
        this.scanColor = null;
    }
}
