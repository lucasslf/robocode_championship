package robocode;

import robocode.robotinterfaces.peer.IAdvancedRobotPeer;

/**
 * Intermediate base for {@link AdvancedRobot} (mirrors Robocode's
 * internal _AdvancedRadiansRobot). Provides the radian-based
 * variants of the advanced movement API.
 */
public class _AdvancedRadiansRobot extends _AdvancedRobot {

    _AdvancedRadiansRobot() {
    }

    private IAdvancedRobotPeer advPeer() {
        if (peer == null) {
            uninitializedException();
        }
        return (IAdvancedRobotPeer) peer;
    }

    public double getHeadingRadians() {
        return advPeer().getBodyHeading();
    }

    public void setTurnLeftRadians(double radians) {
        advPeer().setTurnBody(-radians);
    }

    public void setTurnRightRadians(double radians) {
        advPeer().setTurnBody(radians);
    }

    public void turnLeftRadians(double radians) {
        advPeer().turnBody(-radians);
    }

    public void turnRightRadians(double radians) {
        advPeer().turnBody(radians);
    }

    public double getGunHeadingRadians() {
        return advPeer().getGunHeading();
    }

    public double getRadarHeadingRadians() {
        return advPeer().getRadarHeading();
    }

    public void setTurnGunLeftRadians(double radians) {
        advPeer().setTurnGun(-radians);
    }

    public void setTurnGunRightRadians(double radians) {
        advPeer().setTurnGun(radians);
    }

    public void setTurnRadarLeftRadians(double radians) {
        advPeer().setTurnRadar(-radians);
    }

    public void setTurnRadarRightRadians(double radians) {
        advPeer().setTurnRadar(radians);
    }

    public void turnGunLeftRadians(double radians) {
        advPeer().turnGun(-radians);
    }

    public void turnGunRightRadians(double radians) {
        advPeer().turnGun(radians);
    }

    public void turnRadarLeftRadians(double radians) {
        advPeer().turnRadar(-radians);
    }

    public void turnRadarRightRadians(double radians) {
        advPeer().turnRadar(radians);
    }

    public double getGunTurnRemainingRadians() {
        return advPeer().getGunTurnRemaining();
    }

    public double getRadarTurnRemainingRadians() {
        return advPeer().getRadarTurnRemaining();
    }

    public double getTurnRemainingRadians() {
        return advPeer().getBodyTurnRemaining();
    }
}
