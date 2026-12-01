package lucasslf.battle_engine.test;

import robocode.Robot;

/**
 * Fires a few shots, moves a little, then returns. Used to check
 * the fire path and the recording's shot/bullet events.
 *
 * <p>It fires for 40 iterations (well past the ~30 turns the gun
 * needs to cool from its 3.0 start-of-round heat), so shots are
 * actually produced despite the initial heat (slice 4).
 */
public class ShooterRobot extends Robot {

    @Override
    public void run() {
        for (int i = 0; i < 40; i++) {
            fire(1);
            ahead(10);
        }
    }
}
