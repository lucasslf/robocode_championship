package robocode.robotinterfaces.peer;

/** Standard robot peer: stop/resume, radar, adjust flags. */
public interface IStandardRobotPeer extends IBasicRobotPeer {
    void stop(boolean overwrite);

    void resume();

    void turnRadar(double radians);

    void setAdjustGunForBodyTurn(boolean independent);

    void setAdjustRadarForGunTurn(boolean independent);

    void setAdjustRadarForBodyTurn(boolean independent);
}
