package lucasslf.battle_engine;

/** Mutable per-bullet flight state, owned by the engine. */
final class BulletState {

    final int id;
    final String owner;
    final double power;
    final double speed;
    double x;
    double y;
    /** Heading in radians, 0 = north, clockwise. */
    double heading;
    boolean active = true;
    /** Turn the bullet was created on; it first moves the next turn (slice 4). */
    final long createdTurn;

    BulletState(int id, String owner, double power, double speed,
                double x, double y, double heading, long createdTurn) {
        this.id = id;
        this.owner = owner;
        this.power = power;
        this.speed = speed;
        this.x = x;
        this.y = y;
        this.heading = heading;
        this.createdTurn = createdTurn;
    }

    /** A snapshot in the public API shape, for events. */
    robocode.Bullet toBullet(String victim) {
        return new robocode.Bullet(x, y, heading, power, owner, victim, active, id);
    }
}
