package fixtures;

import robocode.Robot;
import robocode.ScannedRobotEvent;

/** Malicious fixture: loads a class by name. Must be rejected. */
public class ReflectionRobot extends Robot {
    @Override
    public void run() {
        try {
            Class<?> c = Class.forName("java.lang.String");
            out.println(c.getName());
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
