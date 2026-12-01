package robocode.robotinterfaces;

/** Paint robot API: access to the paint event listener. */
public interface IPaintRobot extends IBasicRobot {
    IPaintEvents getPaintEventListener();
}
