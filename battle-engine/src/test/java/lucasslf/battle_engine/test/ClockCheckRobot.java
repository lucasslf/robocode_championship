package lucasslf.battle_engine.test;

import java.util.ArrayList;
import java.util.List;
import robocode.AdvancedRobot;
import robocode.HitByBulletEvent;
import robocode.ScannedRobotEvent;

/**
 * Spins its radar and records, for every scan and every bullet hit,
 * the clock the handler observes ({@code getTime()}) against the
 * event's own time. Used for the event-timing checks: the original
 * engine has no offset (event time == handler clock), so every
 * recorded pair must be equal.
 */
public class ClockCheckRobot extends AdvancedRobot {

    private final List<long[]> scanPairs = new ArrayList<>();
    private final List<long[]> hitPairs = new ArrayList<>();

    @Override
    public void run() {
        setTurnRadarRight(Double.POSITIVE_INFINITY);
        while (true) {
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        scanPairs.add(new long[]{getTime(), e.getTime()});
    }

    @Override
    public void onHitByBullet(HitByBulletEvent e) {
        hitPairs.add(new long[]{getTime(), e.getTime()});
    }

    /** Pairs of (handler clock, event time) for scans, in delivery order. */
    public List<long[]> scanPairs() {
        return List.copyOf(scanPairs);
    }

    /** Pairs of (handler clock, event time) for bullet hits, in delivery order. */
    public List<long[]> hitPairs() {
        return List.copyOf(hitPairs);
    }
}
