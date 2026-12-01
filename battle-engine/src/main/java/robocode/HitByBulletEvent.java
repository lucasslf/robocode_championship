package robocode;

/** Fired when this robot is hit by a bullet. Bearing is radians in the constructor. */
public final class HitByBulletEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final double bearing; // radians, relative to own heading
    private final Bullet bullet;

    public HitByBulletEvent(double bearing, Bullet bullet) {
        this.bearing = bearing;
        this.bullet = bullet;
    }

    public double getBearing() {
        return Math.toDegrees(bearing);
    }

    public double getBearingRadians() {
        return bearing;
    }

    public Bullet getBullet() {
        return bullet;
    }

    public double getHeading() {
        return Math.toDegrees(bullet.getHeadingRadians());
    }

    public double getHeadingDegrees() {
        return getHeading();
    }

    public double getHeadingRadians() {
        return bullet.getHeadingRadians();
    }

    public String getName() {
        return bullet.getName();
    }

    public double getPower() {
        return bullet.getPower();
    }

    public double getVelocity() {
        return bullet.getVelocity();
    }

    @Override
    int getDefaultPriority() {
        return 20;
    }
}
