package fixtures;

import java.lang.invoke.MethodHandles;
import robocode.Robot;
import robocode.ScannedRobotEvent;

/**
 * Malicious fixture: grabs a MethodHandles lookup. Must be rejected.
 * Note the companion case: ordinary string concatenation also mentions
 * MethodHandles in the constant pool (invokedynamic bootstrap), so the
 * scanner only flags an actual call to lookup(), not the class itself
 * — see BenignUtilRobot, which uses "+" on strings and must pass.
 */
public class MethodHandlesRobot extends Robot {
    @Override
    public void run() {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        out.println(lookup);
        while (true) {
            ahead(100);
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        fire(1);
    }
}
