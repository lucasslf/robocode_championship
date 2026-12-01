package robocode;

import robocode.robotinterfaces.IJuniorRobot;
import robocode.robotinterfaces.peer.IJuniorRobotPeer;

/**
 * The junior robot API — integer-based, one action per call. Kept
 * for binary compatibility with jars built against it. Each method
 * blocks until the action completes, like {@link Robot}'s.
 *
 * <p>The public fields mirror the robot's current state; the engine
 * syncs them after every turn (see {@link #syncFromPeer()}).
 */
public class JuniorRobot extends _RobotBase implements IJuniorRobot {

    public static final int black = 0;
    public static final int white = 1;
    public static final int red = 2;
    public static final int orange = 3;
    public static final int yellow = 4;
    public static final int green = 5;
    public static final int blue = 6;
    public static final int purple = 7;
    public static final int brown = 8;
    public static final int gray = 9;

    public int fieldWidth;
    public int fieldHeight;
    public int others;
    public int energy;
    public int robotX;
    public int robotY;
    public int heading;
    public int gunHeading;
    public int gunBearing;
    public boolean gunReady;
    public int scannedDistance;
    public int scannedAngle;
    public int scannedBearing;
    public int scannedVelocity;
    public int scannedHeading;
    public int scannedEnergy;
    public int hitByBulletAngle;
    public int hitByBulletBearing;
    public int hitRobotAngle;
    public int hitRobotBearing;
    public int hitWallAngle;
    public int hitWallBearing;

    public JuniorRobot() {
    }

    private IJuniorRobotPeer juniorPeer() {
        if (peer == null) {
            uninitializedException();
        }
        return (IJuniorRobotPeer) peer;
    }

    @Override
    public final Runnable getRobotRunnable() {
        return this::run;
    }

    @Override
    public final robocode.robotinterfaces.IBasicEvents getBasicEventListener() {
        // JuniorRobot uses no-arg callbacks; the engine dispatches
        // through the peer instead. Kept for interface compatibility.
        return null;
    }

    /** Called by the engine after every turn to refresh the public fields. */
    public void syncFromPeer() {
        if (peer == null) {
            return;
        }
        fieldWidth = (int) peer.getBattleFieldWidth();
        fieldHeight = (int) peer.getBattleFieldHeight();
        others = peer.getOthers();
        energy = (int) peer.getEnergy();
        robotX = (int) peer.getX();
        robotY = (int) peer.getY();
        heading = (int) Math.toDegrees(peer.getBodyHeading());
        gunHeading = (int) Math.toDegrees(peer.getGunHeading());
        gunReady = peer.getGunHeat() <= 0;
    }

    /** Called by the engine when this robot scans another one. */
    public void setScannedRobot(ScannedRobotEvent event) {
        scannedDistance = (int) event.getDistance();
        scannedAngle = (int) event.getBearing();
        scannedBearing = (int) event.getBearing();
        scannedVelocity = (int) event.getVelocity();
        scannedHeading = (int) event.getHeading();
        scannedEnergy = (int) event.getEnergy();
        onScannedRobot();
    }

    /** Called by the engine when this robot is hit by a bullet. */
    public void setHitByBullet(HitByBulletEvent event) {
        hitByBulletAngle = (int) event.getHeading();
        hitByBulletBearing = (int) event.getBearing();
        onHitByBullet();
    }

    /** Called by the engine when this robot hits another robot. */
    public void setHitRobot(HitRobotEvent event) {
        hitRobotAngle = (int) event.getBearing();
        hitRobotBearing = (int) event.getBearing();
        onHitRobot();
    }

    /** Called by the engine when this robot hits a wall. */
    public void setHitWall(HitWallEvent event) {
        hitWallAngle = (int) event.getBearing();
        hitWallBearing = (int) event.getBearing();
        onHitWall();
    }

    public void run() {
    }

    public void ahead(int distance) {
        juniorPeer().move(distance);
    }

    public void back(int distance) {
        juniorPeer().move(-distance);
    }

    public void bearGunTo(int angle) {
        turnGunTo(angle);
    }

    public void doNothing() {
        juniorPeer().getCall();
    }

    public void doNothing(int turns) {
        for (int i = 0; i < turns; i++) {
            juniorPeer().getCall();
        }
    }

    public void fire() {
        juniorPeer().fire(1);
    }

    public void fire(double power) {
        juniorPeer().fire(power);
    }

    public void onHitByBullet() {
    }

    public void onHitRobot() {
    }

    public void onHitWall() {
    }

    public void onScannedRobot() {
    }

    public void setColors(int bodyColor, int gunColor, int radarColor) {
        // JuniorRobot colors are palette indices; the engine has no
        // renderer in slice 1, so this is a no-op for compatibility.
    }

    public void setColors(int bodyColor, int gunColor, int radarColor,
                          int bulletColor, int scanColor) {
    }

    public void turnAheadLeft(int distance, int degrees) {
        juniorPeer().turnAndMove(Math.toRadians(-degrees), distance);
    }

    public void turnAheadRight(int distance, int degrees) {
        juniorPeer().turnAndMove(Math.toRadians(degrees), distance);
    }

    public void turnBackLeft(int distance, int degrees) {
        juniorPeer().turnAndMove(Math.toRadians(-degrees), -distance);
    }

    public void turnBackRight(int distance, int degrees) {
        juniorPeer().turnAndMove(Math.toRadians(degrees), -distance);
    }

    public void turnGunLeft(int degrees) {
        juniorPeer().turnGun(Math.toRadians(-degrees));
    }

    public void turnGunRight(int degrees) {
        juniorPeer().turnGun(Math.toRadians(degrees));
    }

    public void turnGunTo(int angle) {
        double diff = robocode.util.Utils.normalRelativeAngleDegrees(angle - gunHeading);
        juniorPeer().turnGun(Math.toRadians(diff));
    }

    public void turnLeft(int degrees) {
        juniorPeer().turnBody(Math.toRadians(-degrees));
    }

    public void turnRight(int degrees) {
        juniorPeer().turnBody(Math.toRadians(degrees));
    }

    public void turnTo(int angle) {
        double diff = robocode.util.Utils.normalRelativeAngleDegrees(angle - heading);
        juniorPeer().turnBody(Math.toRadians(diff));
    }
}
