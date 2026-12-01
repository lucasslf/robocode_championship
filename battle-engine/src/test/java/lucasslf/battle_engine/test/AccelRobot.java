package lucasslf.battle_engine.test;

import robocode.Robot;

/**
 * Deterministic mover for the deceleration-profile check: one
 * {@code ahead(100)} from rest, then done. The old engine covers
 * exactly 100 px in 18 turns with velocities
 * 1,2,3,4,5,6,7,8,8,8,8,8,8,8,7,5,3,1 (see
 * reference-battles/probe/README.md).
 */
public class AccelRobot extends Robot {

    @Override
    public void run() {
        ahead(100);
    }
}
