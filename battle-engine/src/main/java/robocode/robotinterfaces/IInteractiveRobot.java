package robocode.robotinterfaces;

/** Interactive robot API: access to the interactive event listener. */
public interface IInteractiveRobot extends IBasicRobot {
    IInteractiveEvents getInteractiveEventListener();
}
