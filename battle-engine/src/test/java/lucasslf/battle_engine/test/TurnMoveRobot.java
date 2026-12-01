package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;

/**
 * Deterministic mover for the turn-rate check: from rest, move ahead
 * and turn the body at the same time. The old engine turns
 * 10 degrees on the first turn (the rate at the starting velocity 0),
 * then 9.25, 8.5, ... as the velocity ramps up — the turn rate for a
 * turn comes from the velocity at the START of that turn.
 */
public class TurnMoveRobot extends AdvancedRobot {

    @Override
    public void run() {
        setAhead(200);
        setTurnRight(90);
        for (int i = 0; i < 30; i++) {
            execute();
        }
    }
}
