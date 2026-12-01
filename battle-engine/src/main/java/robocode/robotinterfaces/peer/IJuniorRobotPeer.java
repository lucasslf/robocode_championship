package robocode.robotinterfaces.peer;

/** Junior robot peer: combined turn-and-move. */
public interface IJuniorRobotPeer extends IBasicRobotPeer {
    void turnAndMove(double turnRadians, double distance);
}
