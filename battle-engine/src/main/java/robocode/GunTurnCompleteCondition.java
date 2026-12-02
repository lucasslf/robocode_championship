package robocode;

/** True once the robot's gun turn has completed. */
public class GunTurnCompleteCondition extends Condition {

    private final AdvancedRobot robot;

    public GunTurnCompleteCondition(AdvancedRobot robot) {
        this(robot, 80);
    }

    public GunTurnCompleteCondition(AdvancedRobot robot, int priority) {
        super("robocode.GunTurnCompleteCondition", priority);
        this.robot = robot;
    }

    @Override
    public boolean test() {
        return robot.getGunTurnRemaining() == 0;
    }

    @Override
    public final void cleanup() {
    }
}
