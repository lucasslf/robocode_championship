package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;

/**
 * Aims at the target on scan and shoots it: one power-3 bullet,
 * then power-1 bullets whenever the gun is cool. The target is a
 * stationary NoOpRobot, so every well-aimed shot hits. Used for the
 * slice-4 bullet damage / energy-gain checks (a power-3 hit is 16
 * damage; the shooter's energy must be able to exceed 100 from hit
 * bonuses, since the old engine has no 100 cap).
 */
public class AimerRobot extends AdvancedRobot {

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
        // Aim the gun at the target's absolute bearing.
        double wantGun = getHeading() + targetBearing;
        double turn = wantGun - getGunHeading();
        while (turn > 180) {
            turn -= 360;
        }
        while (turn < -180) {
            turn += 360;
        }
        turnGunRight(turn);
        // The gun starts the round hot (3.0, slice 4): wait for it to
        // cool before the power-3 shot, or the shot is refused.
        while (getGunHeat() > 0) {
            execute();
        }
        fire(3);
        // Let the slow power-3 bullet (11 px/turn) reach the target
        // before firing faster power-1 bullets (17 px/turn), or the
        // later bullets rear-end it and both are destroyed.
        for (int i = 0; i < 50; i++) {
            execute();
        }
        for (int i = 0; i < 200; i++) {
            fire(1);
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        targetBearing = e.getBearing();
        scanned = true;
    }
}
