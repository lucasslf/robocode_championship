package lucasslf.battle_engine;

/** Mutable per-bullet flight state, owned by the engine. */
final class BulletState {

    final int id;
    /** Owner's unique participant identity (see RobotHost.identity). */
    final String owner;
    /** Owner's robot-visible name ("name version") for Bullet snapshots. */
    final String ownerDisplayName;
    final double power;
    final double speed;
    double x;
    double y;
    /** Heading in radians, 0 = north, clockwise. */
    double heading;
    boolean active = true;
    /** Robot-visible bullet object returned at fire time, kept current. */
    robocode.Bullet robotBullet;
    /** Turn the bullet was created on; it first moves the next turn (slice 4). */
    final long createdTurn;
    /** Bullet color at fire time (hex), or null if unset (F10):
     * changing bullet color must not recolor bullets in flight. */
    String color;

    // Slice 7: the bullet's most recent movement segment, from
    // (prevX, prevY) to (x, y). The bullet-bullet check (and the
    // robot hit test) compare movement segments, not end positions.
    // A bullet that has not moved yet has no segment
    // (hasSegment == false) and cannot take part in a bullet-bullet
    // collision. The other bullet's segment in a check is its most
    // recent one — the current turn's if it was already processed
    // this turn, else the previous turn's — which falls out of
    // storing the segment here and updating it when the bullet moves.
    double prevX;
    double prevY;
    boolean hasSegment = false;

    // Slice 7: turns left in the explosion state after the bullet is
    // destroyed (0 while live). While exploding it does not move and
    // cannot collide with anything; it is removed when this reaches 0.
    int explosionTurnsLeft = 0;

    BulletState(int id, String owner, String ownerDisplayName, double power, double speed,
                double x, double y, double heading, long createdTurn) {
        this.id = id;
        this.owner = owner;
        this.ownerDisplayName = ownerDisplayName;
        this.power = power;
        this.speed = speed;
        this.x = x;
        this.y = y;
        this.heading = heading;
        this.createdTurn = createdTurn;
        this.prevX = x;
        this.prevY = y;
    }

    void syncRobotBullet(String victim) {
        if (robotBullet != null) {
            robotBullet.update(x, y, heading, victim, active);
        }
    }

    /** A snapshot in the public API shape, for events. */
    robocode.Bullet toBullet(String victim) {
        return new robocode.Bullet(x, y, heading, power, ownerDisplayName, victim, active, id);
    }
}
