package fixtures;

import robocode.Robot;
import robocode.ScannedRobotEvent;

/** Malicious fixture: spawns a process. Must be rejected (Runtime). */
public class RuntimeExecRobot extends Robot {
    @Override
    public void run() {
        try {
            Runtime.getRuntime().exec("id");
        } catch (Exception ignored) {
        }
        while (true) {
            ahead(100);
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        fire(1);
    }
}
