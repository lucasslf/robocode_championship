package lucasslf.battle_engine.protocol;

/**
 * A robot-side protocol fault (docs/phase2-design.md section 3.4):
 * malformed or oversized frame, unknown field, wrong seq/nonce,
 * duplicate reply, non-finite or wrong-typed value, and the like.
 *
 * <p>When the Phase 2 supervisor exists, this exception is the
 * attributable-fault signal for that robot (forfeit, section 8) —
 * never a reason to repair or guess at the frame. Trusted-side
 * construction bugs are {@link IllegalArgumentException} instead, so
 * the two can never be confused.
 */
public final class ProtocolViolationException extends Exception {

    private static final long serialVersionUID = 1L;

    public ProtocolViolationException(String message) {
        super(message);
    }
}
