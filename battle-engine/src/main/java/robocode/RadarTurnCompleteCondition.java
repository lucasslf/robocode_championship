package robocode;

/** True once the robot's radar turn has completed. */
public class RadarTurnCompleteCondition extends Condition {

    private final AdvancedRobot robot;

    public RadarTurnCompleteCondition(AdvancedRobot robot) {
        this(robot, 80);
    }

    public RadarTurnCompleteCondition(AdvancedRobot robot, int priority) {
        super("robocode.RadarTurnCompleteCondition", priority);
        this.robot = robot;
    }

    @Override
    public boolean test() {
        return robot.getRadarTurnRemaining() == 0;
    }

    @Override
    public void cleanup() {
    }
}
