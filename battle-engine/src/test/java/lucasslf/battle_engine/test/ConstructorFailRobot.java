package lucasslf.battle_engine.test;

import robocode.Robot;

/**
 * Issue #149 probe: construction succeeds for load + round 1
 * reset, then throws on the round 2 reset, so the engine must
 * attribute the re-instantiation failure to this robot's index.
 */
public class ConstructorFailRobot extends Robot {

    public static int constructions;

    public ConstructorFailRobot() {
        if (++constructions >= 3) {
            throw new IllegalStateException("constructor sabotage");
        }
    }

    @Override
    public void run() {
        // Intentionally empty.
    }
}
