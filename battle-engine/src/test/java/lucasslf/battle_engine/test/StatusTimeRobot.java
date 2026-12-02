package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.StatusEvent;

/**
 * Pins the RobotStatus clock (real-bot-compat fix): on the
 * original engine status.getTime() == event time == observed
 * clock on every turn (StatusTimeProbe). Ours was one less (the
 * 0-based simulation label), so a bot checking scan freshness
 * against the status clock saw every scan as stale.
 */
public class StatusTimeRobot extends AdvancedRobot {

    public long firstEvTime = -1;
    public long maxStatusDiff;
    public long maxClockDiff;
    public int statuses;

    @Override
    public void run() {
        while (true) {
            execute();
        }
    }

    @Override
    public void onStatus(StatusEvent e) {
        if (statuses == 0) {
            firstEvTime = e.getTime();
        }
        statuses++;
        maxStatusDiff = Math.max(maxStatusDiff,
                Math.abs(e.getStatus().getTime() - e.getTime()));
        maxClockDiff = Math.max(maxClockDiff,
                Math.abs(getTime() - e.getTime()));
    }
}
