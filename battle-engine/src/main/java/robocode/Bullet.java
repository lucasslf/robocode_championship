package robocode;

import java.io.Serializable;

/**
 * A bullet in flight, as seen by robots. The engine creates a fresh
 * snapshot for each event (the victim is filled in once the bullet
 * hits something).
 */
public class Bullet implements Serializable {

    private static final long serialVersionUID = 1L;

    private double x;
    private double y;
    private double heading; // radians
    private final double power;
    private final String ownerName;
    private String victimName;
    private boolean active;
    private final int bulletId;

    public Bullet(double x, double y, double heading, double power,
                  String ownerName, String victimName, boolean isActive, int bulletId) {
        this.x = x;
        this.y = y;
        this.heading = heading;
        this.power = power;
        this.ownerName = ownerName;
        this.victimName = victimName;
        this.active = isActive;
        this.bulletId = bulletId;
    }

    @Override
    public boolean equals(Object obj) {
        if (obj instanceof Bullet other) {
            return bulletId == other.bulletId && ownerName.equals(other.ownerName);
        }
        return false;
    }

    @Override
    public int hashCode() {
        return 31 * bulletId + ownerName.hashCode();
    }

    public double getHeading() {
        return Math.toDegrees(heading);
    }

    public double getHeadingRadians() {
        return heading;
    }

    public String getName() {
        return ownerName;
    }

    public double getPower() {
        return power;
    }

    public double getVelocity() {
        return Rules.getBulletSpeed(power);
    }

    public String getVictim() {
        return victimName;
    }

    public double getX() {
        return x;
    }

    public double getY() {
        return y;
    }

    public boolean isActive() {
        return active;
    }

    int getBulletId() {
        return bulletId;
    }

    /** Engine-only: keep the robot-visible bullet current as it flies
     * (old engine updates the object returned by fireBullet/
     * setFireBullet every turn — probe-proven 2026-12-02). */
    public void update(double x, double y, double heading, String victim, boolean active) {
        this.x = x;
        this.y = y;
        this.heading = heading;
        this.victimName = victim;
        this.active = active;
    }
}
