package lucasslf.battle_engine.test;

import robocode.Robot;

/**
 * Deterministic mover for the gun-turn idle-turn check (hit-rate gap):
 * turns the gun 360 degrees (18 turns), then moves ahead 100. On the
 * old engine the robot idles for exactly one turn after the gun turn
 * completes before the move starts (half-cycle 37 turns, not 36).
 */
public class GunTurnIdleRobot extends Robot {

    @Override
    public void run() {
        turnGunRight(360);
        ahead(100);
    }
}
