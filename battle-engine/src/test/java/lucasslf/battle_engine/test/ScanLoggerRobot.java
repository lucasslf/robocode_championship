package lucasslf.battle_engine.test;

import java.util.ArrayList;
import java.util.List;
import robocode.Robot;
import robocode.ScannedRobotEvent;

/**
 * Turns the radar 1 degree per turn (clockwise by default) and logs
 * every scan event's time. Used for the slice-3 scan-rule checks:
 * a 1-degree sweep across a target's angular span must produce a run
 * of scans on consecutive turns (the old engine fires on every turn
 * the target is in the beam; the slice-2 sweep-crossing rule fired
 * at most once per crossing).
 */
public class ScanLoggerRobot extends Robot {

    private final boolean clockwise;
    private final List<Long> scanTimes = new ArrayList<>();

    public ScanLoggerRobot() {
        this(true);
    }

    public ScanLoggerRobot(boolean clockwise) {
        this.clockwise = clockwise;
    }

    @Override
    public void run() {
        while (true) {
            if (clockwise) {
                turnRadarRight(1);
            } else {
                turnRadarLeft(1);
            }
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent event) {
        scanTimes.add(event.getTime());
    }

    /** Event times of the scans this robot received, in delivery order. */
    public List<Long> scanTimes() {
        return List.copyOf(scanTimes);
    }
}
