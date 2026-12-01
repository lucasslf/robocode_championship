package fixtures;

import robocode.Robot;
import robocode.ScannedRobotEvent;

/** Malicious fixture: kills its own process. Must be rejected. */
public class SystemExitRobot extends Robot {
    @Override
    public void run() {
        System.exit(0);
        while (true) {
            ahead(100);
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        fire(1);
    }
}
