package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;

/**
 * Slice-3 rescan check: sweeps the radar 1 degree per turn until the
 * first scan, then freezes the radar and calls scan() every turn.
 * The old engine fires a scan on about every other in-beam turn in
 * this situation; this engine fires on every in-beam turn (see the
 * scan-rule note in BattleEngine.doRadarScans).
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
