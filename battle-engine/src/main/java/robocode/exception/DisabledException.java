package robocode.exception;

/** Thrown when a disabled robot is run. */
public class DisabledException extends RobotException {

    private static final long serialVersionUID = 1L;

    public DisabledException() {
        super();
    }

    public DisabledException(String message) {
        super(message);
    }
}
