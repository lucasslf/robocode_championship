package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.HitRobotEvent;
import robocode.ScannedRobotEvent;

/**
 * Repeated-sparse-ram robot (test twin of the reference-battles
 * RamSparse probe). Scans once to find the quiet target, then rams
 * it about once every ~15 turns: drive in until the first ram
 * (counted via onHitRobot), back off 100 px, idle a few turns,
 * repeat. Each ram costs both robots 0.6 energy (1.2 total loss per
 * ram), so ~9 rams reach the 10-energy inactivity reset threshold.
 * If ram damage feeds the shared inactivity accumulator, the
 * counter keeps resetting and neither robot ever drains.
 */
public class RamCycleRobot extends AdvancedRobot {
    private double targetAbsoluteBearing = Double.NaN;
    private volatile boolean rammed;

    @Override
    public void run() {
        setTurnRadarRight(360);
        while (Double.isNaN(targetAbsoluteBearing)) {
            execute();
        }
        setTurnRadarRight(0);
        while (true) {
            double turn = targetAbsoluteBearing - getHeading();
            while (turn > 180) {
                turn -= 360;
            }
            while (turn < -180) {
                turn += 360;
            }
            setTurnRight(turn);
            while (Math.abs(getTurnRemaining()) > 0.001) {
                execute();
            }
            rammed = false;
            setAhead(2000);
            int guard = 0;
            while (!rammed && guard < 60) {
                execute();
                guard++;
            }
            setAhead(0);
            setBack(100);
            guard = 0;
            while (getDistanceRemaining() > 0 && guard < 60) {
                execute();
                guard++;
            }
            for (int i = 0; i < 5; i++) {
                execute();
            }
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        if (Double.isNaN(targetAbsoluteBearing)) {
            targetAbsoluteBearing = getHeading() + e.getBearing();
        }
    }

    @Override
    public void onHitRobot(HitRobotEvent e) {
        rammed = true;
    }
}
