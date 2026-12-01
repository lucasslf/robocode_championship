package robocode.robotinterfaces;

/** Team robot API: access to the team event listener. */
public interface ITeamRobot extends IAdvancedRobot {
    ITeamEvents getTeamEventListener();
}
