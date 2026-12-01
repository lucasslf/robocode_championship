package lucasslf.battle_engine.test;

import robocode.Robot;

/**
 * Deterministic mover for the wall-stop check: drives straight ahead
 * until it hits a wall. The old engine stops it at a fixed
 * robotSize/2 (18 px) from the wall regardless of heading, with wall
 * damage max(0.5*|velocity| - 1, 0).
 */
public class WallRobot extends Robot {

    @Override
    public void run() {
        ahead(10000);
    }
}
