package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;

/**
 * Turn-order test shooter: sweeps its radar and waits until the
 * scanned target's energy drops to 4 or less, then aims at the
 * target's scanned bearing and fires power-1 bullets, re-aiming on
 * every radar sweep, until the target dies. Used with DrainerRobot:
 * the target drains itself to 1 energy by firing, so one power-1
 * hit (4 damage) kills it — and the death turn pins the turn order
 * (see DrainerRobot).
 */
public class SniperRobot extends AdvancedRobot {

    private double targetBearing;
    private double targetEnergy = 100;
    private boolean scanned;

    @Override
    public void run() {
        setAdjustGunForRobotTurn(true);
        setAdjustRadarForGunTurn(true);
        setAdjustRadarForRobotTurn(true);
        while (!scanned || targetEnergy > 4) {
            turnRadarRight(45);
        }
        while (true) {
            turnRadarRight(45);
            aimGunAtTarget();
            fire(1);
            execute();
        }
    }

    private void aimGunAtTarget() {
        double wantGun = getHeading() + targetBearing;
        double turn = wantGun - getGunHeading();
        while (turn > 180) {
            turn -= 360;
        }
        while (turn < -180) {
            turn += 360;
        }
        turnGunRight(turn);
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        targetBearing = e.getBearing();
        targetEnergy = e.getEnergy();
        scanned = true;
    }
}
