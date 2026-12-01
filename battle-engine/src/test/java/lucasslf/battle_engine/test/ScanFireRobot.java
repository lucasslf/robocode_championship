package lucasslf.battle_engine.test;

import robocode.Robot;
import robocode.ScannedRobotEvent;

/**
 * Spins its gun (and radar, locked to it) and fires power 1 on every
 * scan, like the smoke-test robots. Used for the slice-6
 * scan-triggered-fire check: the bullet must fly along the gun
 * heading at the scan (the bearing to the target), not the heading
 * after the turn's gun rotation.
 */
public class ScanFireRobot extends Robot {

    @Override
    public void run() {
        while (true) {
            turnGunRight(360);
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        fire(1);
    }
}
