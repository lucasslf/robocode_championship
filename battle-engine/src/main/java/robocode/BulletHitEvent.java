package robocode;

/** Fired when one of this robot's bullets hits another robot. */
public final class BulletHitEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final String name;
    private final double energy;
    private final Bullet bullet;

    public BulletHitEvent(String name, double energy, Bullet bullet) {
        this.name = name;
        this.energy = energy;
        this.bullet = bullet;
    }

    public Bullet getBullet() {
        return bullet;
    }

    public double getEnergy() {
        return energy;
    }

    public double getLife() {
        return energy;
    }

    public String getName() {
        return name;
    }

    public double getRobotLife() {
        return energy;
    }

    public String getRobotName() {
        return name;
    }

    @Override
    int getDefaultPriority() {
        return 50;
    }
}
