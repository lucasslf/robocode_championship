package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;

/**
 * Aims at the target on scan, then fires a power-1 bullet on every
 * turn where getTime() % 13 == 0 (mirroring the old-engine
 * bullet-bullet probe, whose two robots fired in lockstep so their
 * bullets met head-on). Used for the slice-4 bullet-bullet check:
 * two robots firing at each other must produce bullet_hit_bullet
 * events and no bullet hits from the collided volleys.
 */
public class DuelRobot extends AdvancedRobot {

    private boolean scanned;
    private double targetBearing;

    @Override
    public void run() {
        setAdjustGunForRobotTurn(true);
        setAdjustRadarForGunTurn(true);
        setAdjustRadarForRobotTurn(true);
        while (!scanned) {
            turnRadarRight(45);
        }
        double wantGun = getHeading() + targetBearing;
        double turn = wantGun - getGunHeading();
        while (turn > 180) {
            turn -= 360;
        }
        while (turn < -180) {
            turn += 360;
        }
        turnGunRight(turn);
        while (true) {
            if (getTime() % 13 == 0) {
                fire(1);
            }
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        targetBearing = e.getBearing();
        scanned = true;
    }
}
