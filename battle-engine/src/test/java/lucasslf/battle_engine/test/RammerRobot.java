package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;

/**
 * Drives straight into the target (like the old-engine ram probe):
 * scan once, turn the body toward the target, drive ahead until
 * something stops it. Used for the slice-4 collision check: the
 * old engine cancels the ramming move (the robot stays at its
 * pre-move position and its ahead() returns), so the pair must not
 * grind — exactly one robot_hit event per encounter, both robots
 * at 99.4 energy after it, and the rammer's position frozen after
 * the collision turn.
 */
public class RammerRobot extends AdvancedRobot {

    private boolean scanned;
    private double targetBearing;

    @Override
    public void run() {
        while (!scanned) {
            turnRadarRight(45);
        }
        turnRight(targetBearing);
        ahead(2000);
        while (true) {
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        targetBearing = e.getBearing();
        scanned = true;
    }
}
