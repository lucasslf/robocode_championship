package robocode;

import robocode.robotinterfaces.peer.IAdvancedRobotPeer;

/**
 * Intermediate base for {@link AdvancedRobot} (mirrors Robocode's
 * internal _AdvancedRobot). Provides the degree-based variants of
 * the advanced movement API and the turn-completion helpers.
 */
public class _AdvancedRobot extends Robot {

    _AdvancedRobot() {
    }

    private IAdvancedRobotPeer advPeer() {
        if (peer == null) {
            uninitializedException();
        }
        return (IAdvancedRobotPeer) peer;
    }

    public void setTurnGunLeftDegrees(double degrees) {
        advPeer().setTurnGun(Math.toRadians(-degrees));
    }

    public void setTurnGunRightDegrees(double degrees) {
        advPeer().setTurnGun(Math.toRadians(degrees));
    }

    public void turnRadarRightDegrees(double degrees) {
        advPeer().turnRadar(Math.toRadians(degrees));
    }

    public void setTurnRightDegrees(double degrees) {
        advPeer().setTurnBody(Math.toRadians(degrees));
    }

    public void setTurnRadarLeftDegrees(double degrees) {
        advPeer().setTurnRadar(Math.toRadians(-degrees));
    }

    public void setTurnLeftDegrees(double degrees) {
        advPeer().setTurnBody(Math.toRadians(-degrees));
    }

    public double getHeadingDegrees() {
        return getHeading();
    }

    public void turnLeftDegrees(double degrees) {
        advPeer().turnBody(Math.toRadians(-degrees));
    }

    public void turnRightDegrees(double degrees) {
        advPeer().turnBody(Math.toRadians(degrees));
    }

    /** Waits for the current turn to complete (same as execute()). */
    public void endTurn() {
        advPeer().execute();
    }

    public double getGunHeadingDegrees() {
        return getGunHeading();
    }

    public double getRadarHeadingDegrees() {
        return getRadarHeading();
    }

    /**
     * Slice 1: always 0. In Robocode this counts turns waited for
     * turn completion; the engine's turn gate does not need it
     * (TurnCompleteCondition tests getTurnRemaining() instead).
     */
    public int getWaitCount() {
        return 0;
    }

    public void setTurnRadarRightDegrees(double degrees) {
        advPeer().setTurnRadar(Math.toRadians(degrees));
    }

    public void turnGunLeftDegrees(double degrees) {
        advPeer().turnGun(Math.toRadians(-degrees));
    }

    public void turnGunRightDegrees(double degrees) {
        advPeer().turnGun(Math.toRadians(degrees));
    }

    public void turnRadarLeftDegrees(double degrees) {
        advPeer().turnRadar(Math.toRadians(-degrees));
    }

    public int getMaxWaitCount() {
        return 0;
    }
}
