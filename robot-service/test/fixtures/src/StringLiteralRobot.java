package fixtures;

import robocode.Robot;
import robocode.ScannedRobotEvent;

/**
 * Benign fixture: mentions dangerous class names only inside a string
 * literal. A string constant is not a reference, so this must pass —
 * it pins the scanner's precision (constant-pool matching, not a raw
 * byte search over the class file).
 */
public class StringLiteralRobot extends Robot {
    @Override
    public void run() {
        out.println("I mention java/io/File and java/net/Socket in a string");
        while (true) {
            ahead(100);
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        fire(1);
    }
}
