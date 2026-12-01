package fixtures;

import java.net.Socket;
import robocode.Robot;
import robocode.ScannedRobotEvent;

/** Malicious fixture: opens a network socket. Must be rejected. */
public class NetworkRobot extends Robot {
    @Override
    public void run() {
        try {
            Socket s = new Socket("example.com", 80);
            s.close();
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
