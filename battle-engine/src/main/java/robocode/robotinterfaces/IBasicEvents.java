package robocode.robotinterfaces;

import robocode.BulletHitBulletEvent;
import robocode.BulletHitEvent;
import robocode.BulletMissedEvent;
import robocode.DeathEvent;
import robocode.HitByBulletEvent;
import robocode.HitRobotEvent;
import robocode.HitWallEvent;
import robocode.RobotDeathEvent;
import robocode.ScannedRobotEvent;
import robocode.StatusEvent;
import robocode.WinEvent;

/** Basic event callbacks (the onX methods of robocode.Robot). */
public interface IBasicEvents {
    void onStatus(StatusEvent event);

    void onBulletHit(BulletHitEvent event);

    void onBulletHitBullet(BulletHitBulletEvent event);

    void onBulletMissed(BulletMissedEvent event);

    void onDeath(DeathEvent event);

    void onHitByBullet(HitByBulletEvent event);

    void onHitRobot(HitRobotEvent event);

    void onHitWall(HitWallEvent event);

    void onScannedRobot(ScannedRobotEvent event);

    void onRobotDeath(RobotDeathEvent event);

    void onWin(WinEvent event);
}
