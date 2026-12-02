package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;
import robocode.util.Utils;

/**
 * Pins the run-return behavior (real-bot-compat fix): run() sets the
 * radar spinning and RETURNS immediately, with no loop — Derp and
 * Test0 are built this way (their run() returns in 0-11 ms) and
 * went completely inert on this engine. The old engine keeps
 * dispatching events to a robot whose run() has returned
 * (probe-proven: ReturnProbe scores 3712 there), so this robot's
 * onScannedRobot must still fire after run() returns. Before the
 * fix it fired 0 shots.
 */
public class ReturnProbeRobot extends AdvancedRobot {

    @Override
    public void run() {
        setTurnRadarRight(Double.POSITIVE_INFINITY);
        // Deliberately no loop: run() returns at once.
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        setTurnGunRight(Utils.normalRelativeAngleDegrees(
                getHeading() + e.getBearing() - getGunHeading()));
        setFire(1.0);
    }
}
