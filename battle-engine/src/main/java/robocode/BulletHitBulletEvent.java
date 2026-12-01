package robocode;

/** Fired when one of this robot's bullets hits another bullet. */
public final class BulletHitBulletEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final Bullet bullet;
    private final Bullet hitBullet;

    public BulletHitBulletEvent(Bullet bullet, Bullet hitBullet) {
        this.bullet = bullet;
        this.hitBullet = hitBullet;
    }

    public Bullet getBullet() {
        return bullet;
    }

    public Bullet getHitBullet() {
        return hitBullet;
    }

    @Override
    int getDefaultPriority() {
        return 55;
    }
}
