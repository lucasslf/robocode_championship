package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;

/**
 * Shared-inactivity probe robot (test twin of the reference-battles
 * InactivityShooter probe). Scans once to find the quiet robot, aims
 * its gun 180 degrees away from it, then fires power 1 whenever the
 * gun is cool — losing 1 energy per shot, never hitting anything.
 * If the inactivity counter is shared, this robot's firing keeps the
 * whole battle active and a quiet opponent never drains.
 */
public class ShootAwayRobot extends AdvancedRobot {
    private double targetBearing = Double.NaN;

    @Override
    public void run() {
        setTurnRadarRight(360);
        while (Double.isNaN(targetBearing)) {
            execute();
        }
        setTurnRadarRight(0);
        execute();
        double absoluteBearing = getHeading() + targetBearing;
        double awayHeading = absoluteBearing + 180;
        double gunTurn = awayHeading - getGunHeading();
        while (gunTurn > 180) {
            gunTurn -= 360;
        }
        while (gunTurn < -180) {
            gunTurn += 360;
        }
        setTurnGunRight(gunTurn);
        while (Math.abs(getGunTurnRemaining()) > 0.001) {
            execute();
        }
        while (true) {
            setFire(1);
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        if (Double.isNaN(targetBearing)) {
            targetBearing = e.getBearing();
        }
    }
}
