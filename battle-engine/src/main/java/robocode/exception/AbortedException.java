package robocode.exception;

/** Thrown on the robot thread when its turn is aborted. */
public class AbortedException extends RobotException {

    private static final long serialVersionUID = 1L;

    public AbortedException() {
        super();
    }

    public AbortedException(String message) {
        super(message);
    }
}
