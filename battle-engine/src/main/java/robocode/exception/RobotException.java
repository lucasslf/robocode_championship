package robocode.exception;

/** Base class for robot exceptions. */
public class RobotException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RobotException() {
        super();
    }

    public RobotException(String message) {
        super(message);
    }
}
