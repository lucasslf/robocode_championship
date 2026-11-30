package smoke;

import robocode.Robot;
import robocode.ScannedRobotEvent;

/**
 * Minimal Robocode robot used only by the smoke test. It moves back and
 * forth, spins its gun, and fires when it scans the other robot.
 */
public class SmokeBotA extends Robot {
    @Override
    public void run() {
        while (true) {
            ahead(100);
            turnGunRight(360);
            back(100);
            turnGunRight(360);
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        fire(1);
    }
}
