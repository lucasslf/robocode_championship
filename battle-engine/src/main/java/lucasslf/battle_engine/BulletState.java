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

    BulletState(int id, String owner, double power, double speed,
                double x, double y, double heading) {
        this.id = id;
        this.owner = owner;
        this.power = power;
        this.speed = speed;
        this.x = x;
        this.y = y;
        this.heading = heading;
    }

    /** A snapshot in the public API shape, for events. */
    robocode.Bullet toBullet(String victim) {
        return new robocode.Bullet(x, y, heading, power, owner, victim, active, id);
    }
}
