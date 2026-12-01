package robocode;

import java.io.File;
import java.util.Vector;
import robocode.robotinterfaces.IAdvancedEvents;
import robocode.robotinterfaces.IAdvancedRobot;
import robocode.robotinterfaces.peer.IAdvancedRobotPeer;

/**
 * The advanced robot API — non-blocking set* commands plus
 * {@link #execute()}, event queues, custom events and data files.
 * Method signatures match Robocode 1.9.3.9 exactly so existing jars
 * link and run.
 */
public class AdvancedRobot extends _AdvancedRadiansRobot implements IAdvancedRobot, IAdvancedEvents {

    public AdvancedRobot() {
    }

    private IAdvancedRobotPeer advPeer() {
        if (peer == null) {
            uninitializedException();
        }
        return (IAdvancedRobotPeer) peer;
    }

    @Override
    public final IAdvancedEvents getAdvancedEventListener() {
        return this;
    }

    public double getDistanceRemaining() {
        return advPeer().getDistanceRemaining();
    }

    public double getTurnRemaining() {
        return Math.toDegrees(advPeer().getBodyTurnRemaining());
    }

    public double getGunTurnRemaining() {
        return Math.toDegrees(advPeer().getGunTurnRemaining());
    }

    public double getRadarTurnRemaining() {
        return Math.toDegrees(advPeer().getRadarTurnRemaining());
    }

    public void setAhead(double distance) {
        advPeer().setMove(distance);
    }

    public void setBack(double distance) {
        advPeer().setMove(-distance);
    }

    public void setTurnLeft(double degrees) {
        advPeer().setTurnBody(Math.toRadians(-degrees));
    }

    public void setTurnRight(double degrees) {
        advPeer().setTurnBody(Math.toRadians(degrees));
    }

    public void setFire(double power) {
        advPeer().setFire(power);
    }

    public Bullet setFireBullet(double power) {
        return advPeer().setFire(power);
    }

    public void addCustomEvent(Condition condition) {
        advPeer().addCustomEvent(condition);
    }

    public void removeCustomEvent(Condition condition) {
        advPeer().removeCustomEvent(condition);
    }

    public void clearAllEvents() {
        advPeer().clearAllEvents();
    }

    /**
     * Executes the queued set* commands for one turn, then returns.
     * This is the heartbeat of every AdvancedRobot: set commands,
     * execute, repeat.
     */
    public void execute() {
        advPeer().execute();
    }

    public Vector<Event> getAllEvents() {
        return new Vector<>(advPeer().getAllEvents());
    }

    public Vector<BulletHitBulletEvent> getBulletHitBulletEvents() {
        return new Vector<>(advPeer().getBulletHitBulletEvents());
    }

    public Vector<BulletHitEvent> getBulletHitEvents() {
        return new Vector<>(advPeer().getBulletHitEvents());
    }

    public Vector<BulletMissedEvent> getBulletMissedEvents() {
        return new Vector<>(advPeer().getBulletMissedEvents());
    }

    public File getDataDirectory() {
        return advPeer().getDataDirectory();
    }

    public File getDataFile(String filename) {
        return advPeer().getDataFile(filename);
    }

    public long getDataQuotaAvailable() {
        return advPeer().getDataQuotaAvailable();
    }

    public int getEventPriority(String eventClass) {
        return advPeer().getEventPriority(eventClass);
    }

    public Vector<HitByBulletEvent> getHitByBulletEvents() {
        return new Vector<>(advPeer().getHitByBulletEvents());
    }

    public Vector<HitRobotEvent> getHitRobotEvents() {
        return new Vector<>(advPeer().getHitRobotEvents());
    }

    public Vector<HitWallEvent> getHitWallEvents() {
        return new Vector<>(advPeer().getHitWallEvents());
    }

    public Vector<RobotDeathEvent> getRobotDeathEvents() {
        return new Vector<>(advPeer().getRobotDeathEvents());
    }

    public Vector<ScannedRobotEvent> getScannedRobotEvents() {
        return new Vector<>(advPeer().getScannedRobotEvents());
    }

    public Vector<StatusEvent> getStatusEvents() {
        return new Vector<>(advPeer().getStatusEvents());
    }

    public boolean isAdjustGunForRobotTurn() {
        return advPeer().isAdjustGunForBodyTurn();
    }

    public boolean isAdjustRadarForRobotTurn() {
        return advPeer().isAdjustRadarForBodyTurn();
    }

    public boolean isAdjustRadarForGunTurn() {
        return advPeer().isAdjustRadarForGunTurn();
    }

    public void onCustomEvent(CustomEvent event) {
    }

    public void setEventPriority(String eventClass, int priority) {
        advPeer().setEventPriority(eventClass, priority);
    }

    @Override
    public void setInterruptible(boolean interruptible) {
        advPeer().setInterruptible(interruptible);
    }

    public void setMaxTurnRate(double degreesPerTurn) {
        advPeer().setMaxTurnRate(degreesPerTurn);
    }

    public void setMaxVelocity(double velocity) {
        advPeer().setMaxVelocity(velocity);
    }

    public void setResume() {
        advPeer().setResume();
    }

    public void setStop() {
        advPeer().setStop(false);
    }

    public void setStop(boolean overwrite) {
        advPeer().setStop(overwrite);
    }

    public void setTurnGunLeft(double degrees) {
        advPeer().setTurnGun(Math.toRadians(-degrees));
    }

    public void setTurnGunRight(double degrees) {
        advPeer().setTurnGun(Math.toRadians(degrees));
    }

    public void setTurnRadarLeft(double degrees) {
        advPeer().setTurnRadar(Math.toRadians(-degrees));
    }

    public void setTurnRadarRight(double degrees) {
        advPeer().setTurnRadar(Math.toRadians(degrees));
    }

    public void waitFor(Condition condition) {
        advPeer().waitFor(condition);
    }

    @Override
    public void onDeath(DeathEvent event) {
    }

    public void onSkippedTurn(SkippedTurnEvent event) {
    }

    // ---- Radian variants (also declared on _AdvancedRadiansRobot;
    // re-declared here exactly as in Robocode 1.9.3.9). ----

    @Override
    public double getHeadingRadians() {
        return super.getHeadingRadians();
    }

    @Override
    public void setTurnLeftRadians(double radians) {
        super.setTurnLeftRadians(radians);
    }

    @Override
    public void setTurnRightRadians(double radians) {
        super.setTurnRightRadians(radians);
    }

    @Override
    public void turnLeftRadians(double radians) {
        super.turnLeftRadians(radians);
    }

    @Override
    public void turnRightRadians(double radians) {
        super.turnRightRadians(radians);
    }

    @Override
    public double getGunHeadingRadians() {
        return super.getGunHeadingRadians();
    }

    @Override
    public double getRadarHeadingRadians() {
        return super.getRadarHeadingRadians();
    }

    @Override
    public void setTurnGunLeftRadians(double radians) {
        super.setTurnGunLeftRadians(radians);
    }

    @Override
    public void setTurnGunRightRadians(double radians) {
        super.setTurnGunRightRadians(radians);
    }

    @Override
    public void setTurnRadarLeftRadians(double radians) {
        super.setTurnRadarLeftRadians(radians);
    }

    @Override
    public void setTurnRadarRightRadians(double radians) {
        super.setTurnRadarRightRadians(radians);
    }

    @Override
    public void turnGunLeftRadians(double radians) {
        super.turnGunLeftRadians(radians);
    }

    @Override
    public void turnGunRightRadians(double radians) {
        super.turnGunRightRadians(radians);
    }

    @Override
    public void turnRadarLeftRadians(double radians) {
        super.turnRadarLeftRadians(radians);
    }

    @Override
    public void turnRadarRightRadians(double radians) {
        super.turnRadarRightRadians(radians);
    }

    @Override
    public double getGunTurnRemainingRadians() {
        return super.getGunTurnRemainingRadians();
    }

    @Override
    public double getRadarTurnRemainingRadians() {
        return super.getRadarTurnRemainingRadians();
    }

    @Override
    public double getTurnRemainingRadians() {
        return super.getTurnRemainingRadians();
    }
}
