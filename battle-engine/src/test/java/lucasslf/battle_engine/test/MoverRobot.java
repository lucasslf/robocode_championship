package lucasslf.battle_engine.test;

import robocode.Robot;

/**
 * Deterministic mover: the same fixed pattern every round, no
 * randomness, so battles with it are reproducible for the
 * determinism check.
 */
public class MoverRobot extends Robot {

    @Override
    public void run() {
        ahead(100);
        turnRight(90);
        ahead(100);
        turnLeft(90);
        back(50);
    }
}
