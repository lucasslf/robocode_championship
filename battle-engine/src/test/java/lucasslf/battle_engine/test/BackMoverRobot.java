package lucasslf.battle_engine.test;

import robocode.Robot;

/**
 * Backs up exactly 100 px once, then returns. Used for the slice-6
 * back-move check: a backward move must consume its remaining
 * distance and complete in 18 turns, like ahead(100) does — the
 * engine once subtracted |step| from a negative remainder, so
 * back(100) never completed and the robot drifted backward until a
 * wall stopped it.
 */
public class BackMoverRobot extends Robot {

    @Override
    public void run() {
        back(100);
    }
}
