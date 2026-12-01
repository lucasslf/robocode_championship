package robocode.robotinterfaces;

/** Advanced robot API: access to the advanced event listener. */
public interface IAdvancedRobot extends IBasicRobot {
    IAdvancedEvents getAdvancedEventListener();
}
