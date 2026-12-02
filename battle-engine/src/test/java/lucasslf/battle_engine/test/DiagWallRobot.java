package lucasslf.battle_engine.test;

import robocode.Robot;

/**
 * Wall-slide probe robot for the self-test: turns to an absolute
 * heading of 45 degrees, then drives straight ahead (destination far
 * beyond the wall) so it hits a wall diagonally at full speed. The
 * old engine stops such a robot where its line of motion crosses
 * the wall — not at the pure clamp — which is what testWallSlide
 * pins.
 */
public class DiagWallRobot extends Robot {

    @Override
    public void run() {
        turnRight(45.0 - getHeading());
        ahead(10000);
    }
}
