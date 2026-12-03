package fixtures;

import java.io.File;
import java.io.FileInputStream;
import java.io.ObjectInputStream;
import robocode.Robot;
import robocode.ScannedRobotEvent;

/** Malicious fixture: reads a file. Must be rejected (java/io/File). */
public class FileAccessRobot extends Robot {
    @Override
    public void run() {
        File f = new File("/tmp/stolen.txt");
        out.println(f.getAbsolutePath());
        try (ObjectInputStream in = new ObjectInputStream(
                new FileInputStream(f))) {
            out.println(in.readObject());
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
