package lucasslf.battle_engine.test;

import robocode.Robot;

/**
 * Deterministic mover for the gun/radar turn-rate check: turns the
 * gun 360 degrees (20 degrees/turn, so 18 turns), then the radar 360
 * degrees (45 degrees/turn, so 8 turns). Neither rate depends on
 * velocity.
 */
public class GunRadarRobot extends Robot {

    @Override
    public void run() {
        turnGunRight(360);
        turnRadarRight(360);
    }
}
