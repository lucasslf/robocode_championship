package fixtures;

import robocode.Robot;
import robocode.ScannedRobotEvent;
import sun.misc.Unsafe;

/** Malicious fixture: reaches for Unsafe. Must be rejected. */
public class UnsafeRobot extends Robot {
    @Override
    public void run() {
        try {
            Unsafe unsafe = Unsafe.getUnsafe();
            out.println(unsafe);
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
