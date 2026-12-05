package lucasslf.battle_engine;

import java.io.IOException;

/**
 * A battle failure attributable to one participant (issue #149):
 * the robot at {@link #robotIndex()} could not be loaded or
 * re-instantiated for a round. The supervisor forfeits that robot
 * only; the opponent wins instead of taking a double forfeit for
 * the culprit's sabotage.
 *
 * <p>The message carries a structured {@code ROBOT_FAULT} marker
 * line prefix so the sandbox supervisor can attribute the failure
 * from stderr even in a mirror pairing, where both participants
 * share a classname and a name-based match cannot tell them apart.
 * The marker is trustworthy only because {@link RobotOutputGuard}
 * keeps robot-written stderr off the real stderr stream: a robot
 * printing a fake marker (or a fake "cannot instantiate robot
 * &lt;opponent&gt;" line) reaches its own console capture, never
 * the supervisor.
 */
public final class RobotFaultException extends IOException {

    /** Structured stderr marker prefix parsed by the supervisor. */
    public static final String MARKER = "ROBOT_FAULT";

    private final int robotIndex;
    private final String reason;

    public RobotFaultException(int robotIndex, String reason,
                               String detail, Throwable cause) {
        super(MARKER + " index=" + robotIndex + " reason=" + reason
                + ": " + detail, cause);
        this.robotIndex = robotIndex;
        this.reason = reason;
    }

    /** Participant index (0-based, battle order) at fault. */
    public int robotIndex() {
        return robotIndex;
    }

    /** Short machine-readable reason, e.g. {@code instantiate}. */
    public String reason() {
        return reason;
    }
}
