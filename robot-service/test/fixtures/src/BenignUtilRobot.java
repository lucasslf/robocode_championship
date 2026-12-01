package fixtures;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Random;
import robocode.Robot;
import robocode.ScannedRobotEvent;

/** Benign fixture: uses java.util, Math and strings. Must pass. */
public class BenignUtilRobot extends Robot {
    @Override
    public void run() {
        Random random = new Random();
        ArrayList<String> log = new ArrayList<>();
        HashMap<String, Integer> counts = new HashMap<>();
        log.add("start:" + Math.round(random.nextDouble() * 100));
        counts.put("rounds", 1);
        while (true) {
            ahead(100);
            turnGunRight(360);
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        fire(Math.min(3, e.getDistance() / 100 + 1));
    }
}
