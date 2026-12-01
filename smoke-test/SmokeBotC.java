package smoke;

import robocode.Robot;
import robocode.ScannedRobotEvent;

/**
 * Minimal Robocode robot used only by the smoke test. It patrols in a
 * square (turn, then ahead), spins its gun, and fires power 2 when it
 * scans the other robot.
 */
public class SmokeBotC extends Robot {
    @Override
    public void run() {
        while (true) {
            turnRight(90);
            ahead(100);
            turnGunRight(360);
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        fire(2);
    }
}
