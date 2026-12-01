package fixtures;

import robocode.Robot;
import robocode.ScannedRobotEvent;

/** Malicious fixture: declares a native method. Must be rejected. */
public class NativeRobot extends Robot {
    private static native void evil();

    @Override
    public void run() {
        evil();
        while (true) {
            ahead(100);
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        fire(1);
    }
}
