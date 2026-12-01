package fixtures;

import java.io.File;
import robocode.Robot;
import robocode.ScannedRobotEvent;

/** Malicious fixture: reads a file. Must be rejected (java/io/File). */
public class FileAccessRobot extends Robot {
    @Override
    public void run() {
        File f = new File("/tmp/stolen.txt");
        out.println(f.getAbsolutePath());
        while (true) {
            ahead(100);
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        fire(1);
    }
}
