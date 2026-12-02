package lucasslf.battle_engine.test;

import java.util.ArrayList;
import java.util.List;
import robocode.AdvancedRobot;
import robocode.Condition;
import robocode.RadarTurnCompleteCondition;
import robocode.ScannedRobotEvent;

/**
 * Pass-3 self-test robot: sweep to find the target, align the radar
 * on it, then (a) waitFor an already-true condition while perfectly
 * still and (b) turn the gun with the radar frozen. Records scan
 * clocks and the already-true wait's before/after clocks so the
 * self-test can check the old engine's wait/scan-flag semantics:
 * the wait ticks a turn and scans during that tick, and scans
 * arrive while the gun turns.
 */
public class WaitScanRobot extends AdvancedRobot {

    public static final List<Long> scanClocks = new ArrayList<>();
    public static long waitBefore = -1;
    public static long waitAfter = -1;
    public static long gunTurnStart = -1;
    public static long gunTurnEnd = -1;

    private volatile double lastScanAbsBearing;
    private volatile boolean haveScan;

    @Override
    public void run() {
        setAdjustRadarForGunTurn(true);
        setAdjustGunForRobotTurn(true);
        setAdjustRadarForRobotTurn(true);
        setTurnRadarRight(360);
        waitFor(new RadarTurnCompleteCondition(this));
        if (haveScan) {
            double delta = lastScanAbsBearing - getRadarHeadingRadians();
            while (delta > Math.PI) {
                delta -= 2 * Math.PI;
            }
            while (delta < -Math.PI) {
                delta += 2 * Math.PI;
            }
            setTurnRadarRightRadians(delta);
            waitFor(new RadarTurnCompleteCondition(this));
            waitBefore = getTime();
            waitFor(new Condition("alreadyTrue") {
                @Override
                public boolean test() {
                    return true;
                }
            });
            waitAfter = getTime();
            gunTurnStart = getTime();
            turnGunRight(90);
            gunTurnEnd = getTime();
        }
        while (true) {
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        scanClocks.add(getTime());
        lastScanAbsBearing = getHeadingRadians() + e.getBearingRadians();
        haveScan = true;
    }
}
