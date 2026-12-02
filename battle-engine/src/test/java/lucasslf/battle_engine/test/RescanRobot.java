package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;

/**
 * Slice-3 rescan check: sweeps the radar 1 degree per turn until the
 * first scan, then freezes the radar and calls scan() every turn.
 * The scan call itself ticks a turn, so scan()+execute() ticks
 * twice per iteration and scans land on about every other in-beam
 * turn — the old engine's behaviour (probe-proven 2026-12-02).
 */
public class RescanRobot extends AdvancedRobot {

    private volatile boolean scannedOnce;

    @Override
    public void run() {
        while (!scannedOnce) {
            turnRadarRight(1);
        }
        while (true) {
            scan();
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent event) {
        scannedOnce = true;
    }
}
