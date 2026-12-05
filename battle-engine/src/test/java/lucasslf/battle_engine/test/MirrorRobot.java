package lucasslf.battle_engine.test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;

/**
 * Issue #87 self-test robot: two instances of this same class
 * (same classname) fight each other. Each records its data
 * directory (must differ per participant) and shoots at whatever
 * it scans (bullets must be able to hit the same-classname
 * opponent).
 */
public class MirrorRobot extends AdvancedRobot {

    public static final List<String> dataDirectories = new CopyOnWriteArrayList<>();
    public static volatile int bulletHits;

    private double targetBearing;
    private boolean scanned;

    @Override
    public void run() {
        dataDirectories.add(getDataDirectory().getAbsolutePath());
        setAdjustGunForRobotTurn(true);
        setAdjustRadarForGunTurn(true);
        setAdjustRadarForRobotTurn(true);
        while (true) {
            turnRadarRight(45);
            if (scanned) {
                double wantGun = getHeading() + targetBearing;
                double turn = wantGun - getGunHeading();
                while (turn > 180) {
                    turn -= 360;
                }
                while (turn < -180) {
                    turn += 360;
                }
                turnGunRight(turn);
                fire(3);
            }
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        targetBearing = e.getBearing();
        scanned = true;
    }

    @Override
    public void onBulletHit(robocode.BulletHitEvent e) {
        bulletHits++;
    }
}
