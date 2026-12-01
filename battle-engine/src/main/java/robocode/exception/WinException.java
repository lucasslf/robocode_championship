package robocode.exception;

/** Thrown on the robot thread when the robot wins the round. */
public class WinException extends RobotException {

    private static final long serialVersionUID = 1L;

    public WinException() {
        super();
    }

    public WinException(String message) {
        super(message);
    }
}
