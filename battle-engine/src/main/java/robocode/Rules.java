package robocode;

/**
 * Physics constants and formulas. Values verified against
 * Robocode 1.9.3.9's own {@code Rules} class (see README
 * "Physics" — the constants were read off the real jar).
 */
public final class Rules {

    public static final double ACCELERATION = 1.0;
    public static final double DECELERATION = 2.0;
    public static final double MAX_VELOCITY = 8.0;
    public static final double RADAR_SCAN_RADIUS = 1200.0;
    public static final double MIN_BULLET_POWER = 0.1;
    public static final double MAX_BULLET_POWER = 3.0;
    public static final double MAX_TURN_RATE = 10.0;
    public static final double MAX_TURN_RATE_RADIANS = Math.toRadians(MAX_TURN_RATE);
    public static final double GUN_TURN_RATE = 20.0;
    public static final double GUN_TURN_RATE_RADIANS = Math.toRadians(GUN_TURN_RATE);
    public static final double RADAR_TURN_RATE = 45.0;
    public static final double RADAR_TURN_RATE_RADIANS = Math.toRadians(RADAR_TURN_RATE);
    public static final double ROBOT_HIT_DAMAGE = 0.6;
    public static final double ROBOT_HIT_BONUS = 1.2;

    private Rules() {
    }

    /** Max body turn rate (degrees/turn) at the given velocity. */
    public static double getTurnRate(double velocity) {
        return MAX_TURN_RATE - 0.75 * Math.abs(velocity);
    }

    public static double getTurnRateRadians(double velocity) {
        return Math.toRadians(getTurnRate(velocity));
    }

    /** Damage from hitting a wall at the given velocity. */
    public static double getWallHitDamage(double velocity) {
        return Math.max(Math.abs(velocity) * 0.5 - 1, 0);
    }

    /** Damage a bullet of the given power deals on hit. */
    public static double getBulletDamage(double bulletPower) {
        double damage = 4 * bulletPower;
        if (bulletPower > 1) {
            damage += 2 * (bulletPower - 1);
        }
        return damage;
    }

    /** Energy the shooter gains when its bullet hits. */
    public static double getBulletHitBonus(double bulletPower) {
        return 3 * bulletPower;
    }

    /** Bullet speed for the given power. */
    public static double getBulletSpeed(double bulletPower) {
        return 20 - 3 * bulletPower;
    }

    /** Gun heat produced by firing with the given power. */
    public static double getGunHeat(double bulletPower) {
        return 1 + bulletPower / 5;
    }
}
