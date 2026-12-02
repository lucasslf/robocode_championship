package robocode;

/** True once the robot's body turn has completed. */
public class TurnCompleteCondition extends Condition {

    private final AdvancedRobot robot;
    private final int priority;

    public TurnCompleteCondition(AdvancedRobot robot) {
        this(robot, 80);
    }

    public TurnCompleteCondition(AdvancedRobot robot, int priority) {
        super("robocode.TurnCompleteCondition", priority);
        this.robot = robot;
        this.priority = priority;
    }

    @Override
    public boolean test() {
        return robot.getTurnRemaining() == 0;
    }

    @Override
    public void cleanup() {
    }
}
