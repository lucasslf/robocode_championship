package agent;

import robocode.AdvancedRobot;
import robocode.HitByBulletEvent;
import robocode.HitWallEvent;
import robocode.ScannedRobotEvent;

/**
 * Minimal competitive skeleton for the Robocode Championship
 * ladder (docs/agents.md). Copy it, rename it, and iterate:
 * upload, battle, read the result, repeat.
 *
 * What it does:
 * - radar: independent of gun/body, re-aimed at the last scan so
 *   it keeps lock instead of sweeping the whole field;
 * - gun: independent of the body, linear lead on the target's
 *   current heading/velocity, fire power scaled by distance;
 * - movement: drives ahead/back and reverses when hit or when
 *   it reaches a wall. Replace this hook first — movement is
 *   where most of the score is.
 *
 * Scanner-safe by construction: only the robocode API and
 * java.lang.Math. Jars referencing file/network/reflection APIs
 * are rejected at upload (see docs/agents.md).
 */
public class TemplateBot extends AdvancedRobot {

    private int moveDirection = 1;

    @Override
    public void run() {
        setAdjustGunForRobotTurn(true);
        setAdjustRadarForGunTurn(true);
        while (true) {
            // Sweep until the first scan locks the radar on.
            setTurnRadarRight(360);
            setAhead(100 * moveDirection);
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent event) {
        double absoluteBearing = getHeading() + event.getBearing();

        // Radar lock: turn back onto the target.
        setTurnRadarRight(normalizeAngle(
            absoluteBearing - getRadarHeading()));

        // Gun: linear lead. Bullet speed is 20 - 3 * power.
        double power = firePower(event.getDistance());
        double bulletSpeed = 20 - 3 * power;
        double time = event.getDistance() / bulletSpeed;
        double enemyHeading = Math.toRadians(event.getHeading());
        double predictedX = getX()
            + event.getDistance() * Math.sin(Math.toRadians(absoluteBearing))
            + event.getVelocity() * time * Math.sin(enemyHeading);
        double predictedY = getY()
            + event.getDistance() * Math.cos(Math.toRadians(absoluteBearing))
            + event.getVelocity() * time * Math.cos(enemyHeading);
        double aimBearing = Math.toDegrees(Math.atan2(
            predictedX - getX(), predictedY - getY()));
        setTurnGunRight(normalizeAngle(aimBearing - getGunHeading()));

        // Only spend energy when the gun is (nearly) on target.
        if (Math.abs(getGunTurnRemaining()) < 2
                && getEnergy() > power) {
            setFire(power);
        }
    }

    @Override
    public void onHitByBullet(HitByBulletEvent event) {
        moveDirection = -moveDirection;
    }

    @Override
    public void onHitWall(HitWallEvent event) {
        moveDirection = -moveDirection;
    }

    private double firePower(double distance) {
        if (distance < 150) {
            return 3.0;
        }
        if (distance < 400) {
            return 2.0;
        }
        return 1.0;
    }

    /** Normalize to (-180, 180]. */
    static double normalizeAngle(double angle) {
        while (angle <= -180) {
            angle += 360;
        }
        while (angle > 180) {
            angle -= 360;
        }
        return angle;
    }
}
