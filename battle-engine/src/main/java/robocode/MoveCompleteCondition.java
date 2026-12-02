package robocode;

/** True once the robot's movement has completed. */
public class MoveCompleteCondition extends Condition {

    private final AdvancedRobot robot;

    public MoveCompleteCondition(AdvancedRobot robot) {
        this(robot, 80);
    }

    public MoveCompleteCondition(AdvancedRobot robot, int priority) {
        super("robocode.MoveCompleteCondition", priority);
        this.robot = robot;
    }

    @Override
    public boolean test() {
        return robot.getDistanceRemaining() == 0;
    }

    @Override
    public void cleanup() {
    }
}
