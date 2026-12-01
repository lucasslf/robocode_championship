package robocode;

/** Fired every turn with the robot's current status. */
public final class StatusEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final RobotStatus status;

    public StatusEvent(RobotStatus status) {
        this.status = status;
    }

    public RobotStatus getStatus() {
        return status;
    }

    @Override
    int getDefaultPriority() {
        return 99;
    }
}
