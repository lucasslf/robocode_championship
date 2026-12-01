package robocode;

/** Fired when one of this robot's bullets misses (hits a wall). */
public final class BulletMissedEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final Bullet bullet;

    public BulletMissedEvent(Bullet bullet) {
        this.bullet = bullet;
    }

    public Bullet getBullet() {
        return bullet;
    }

    @Override
    int getDefaultPriority() {
        return 60;
    }
}
