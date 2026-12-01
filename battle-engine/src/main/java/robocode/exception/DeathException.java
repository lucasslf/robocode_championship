package robocode.exception;

/** Thrown on the robot thread when the robot dies. */
public class DeathException extends RobotException {

    private static final long serialVersionUID = 1L;

    public DeathException() {
        super();
    }

    public DeathException(String message) {
        super(message);
    }
}
