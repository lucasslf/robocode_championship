package robocode.exception;

/** Thrown when an event interrupts a blocking robot call. */
public class EventInterruptedException extends RobotException {

    private static final long serialVersionUID = 1L;

    private final int priority;

    public EventInterruptedException(int priority) {
        super();
        this.priority = priority;
    }

    public int getPriority() {
        return priority;
    }
}
