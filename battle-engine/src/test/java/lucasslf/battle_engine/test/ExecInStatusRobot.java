package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;
import robocode.StatusEvent;
import robocode.util.Utils;

/**
 * Pins the execute()-in-handler behavior (real-bot-compat fix):
 * run() returns immediately and onStatus calls execute() every turn
 * — jrm.Test0's exact pattern. The same-turn ScannedRobotEvent
 * must still dispatch (after onStatus returns, one turn late, as
 * on the original engine — ExecProbe) and the next status must
 * arrive on time (no growing lag). Before the fix, the nested
 * execute() drained and dispatched the next batch before the
 * current batch finished, so the scan starved under the recursion
 * and this robot never fired.
 */
public class ExecInStatusRobot extends AdvancedRobot {

    public int scans;
    public int statuses;

    @Override
    public void run() {
        // Return immediately, like Test0; setup happens in onStatus.
    }

    @Override
    public void onStatus(StatusEvent e) {
        statuses++;
        if (statuses == 1) {
            setEventPriority("ScannedRobotEvent", 90);
        }
        setInterruptible(false);
        execute();
        setTurnRadarRight(360);
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        scans++;
        setTurnGunRight(Utils.normalRelativeAngleDegrees(
                getHeading() + e.getBearing() - getGunHeading()));
        setFire(1.0);
    }
}
