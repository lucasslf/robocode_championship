package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;

/**
 * Pass-4 adjust-flag turn-math check: with all adjust flags on, a
 * body/gun/radar command of 30/50/70 degrees rotates the headings
 * by 10/30/70 on the first turn (parent rotation counts toward
 * the gun/radar remaining amounts), matching the old engine's
 * Adjust2Probe matrix.
 */
public class AdjustTurnRobot extends AdvancedRobot {

    @Override
    public void run() {
        setAdjustGunForRobotTurn(true);
        setAdjustRadarForGunTurn(true);
        setAdjustRadarForRobotTurn(true);
        setTurnRight(30);
        setTurnGunRight(50);
        setTurnRadarRight(70);
        while (true) {
            execute();
        }
    }
}
