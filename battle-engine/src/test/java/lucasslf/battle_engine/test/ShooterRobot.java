package lucasslf.battle_engine.test;

import robocode.Robot;

/**
 * Fires a few shots, moves a little, then returns. Used to check
 * the fire path and the recording's shot/bullet events.
 */
public class ShooterRobot extends Robot {

    @Override
    public void run() {
        for (int i = 0; i < 5; i++) {
            fire(1);
            ahead(10);
        }
    }
}
