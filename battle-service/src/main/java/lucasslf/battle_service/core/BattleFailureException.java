package lucasslf.battle_service.core;

import java.io.IOException;

/**
 * A classified battle failure (adversarial review 2026-12-04,
 * engine finding 7: no forfeit semantics).
 *
 * <p>The classification decides what happens to the battle:
 * <ul>
 *   <li>{@link Kind#INFRA_BEFORE_START} — supervisor/host failure
 *       before the sandbox process started (netns unavailable in
 *       required mode, temp dir, spawn failure). No robot code ran,
 *       so no result is recorded; the failure is reported as
 *       BattleFailed and the battle is retryable (bounded
 *       private-ladder retry re-emits it with attempt+1).</li>
 *   <li>{@link Kind#ROBOT_FAULT} — attributable to one robot
 *       (unloadable jar, load/re-instantiation failure, death
 *       inside its constructor/static initializer, its
 *       robot_error). That robot forfeits; the opponent wins.
 *       Never a void/reroll.</li>
 *   <li>{@link Kind#UNATTRIBUTABLE_AFTER_START} — the sandbox
 *       started but the failure cannot be attributed to one robot
 *       (invalid recording, crash with no culprit evidence).
 *       Policy: double forfeit — both robots score
 *       0 and are flagged, the battle counts as finished. Voiding
 *       it would reward a losing robot that crashes its way out;
 *       awarding a win to either side would be a coin flip.</li>
 * </ul>
 */
final class BattleFailureException extends IOException {

    enum Kind {
        INFRA_BEFORE_START,
        ROBOT_FAULT,
        UNATTRIBUTABLE_AFTER_START
    }

    private final Kind kind;
    /** 0 = robot1, 1 = robot2, -1 = neither/both. */
    private final int faultRobotIndex;
    private final String reason;

    BattleFailureException(Kind kind, int faultRobotIndex,
                           String reason, String message) {
        super(message);
        this.kind = kind;
        this.faultRobotIndex = faultRobotIndex;
        this.reason = reason;
    }

    BattleFailureException(Kind kind, int faultRobotIndex,
                           String reason, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.faultRobotIndex = faultRobotIndex;
        this.reason = reason;
    }

    static BattleFailureException infra(String message) {
        return new BattleFailureException(
                Kind.INFRA_BEFORE_START, -1, "infra_before_start", message);
    }

    static BattleFailureException infra(String message, Throwable cause) {
        return new BattleFailureException(
                Kind.INFRA_BEFORE_START, -1, "infra_before_start",
                message, cause);
    }

    static BattleFailureException robotFault(int index, String reason,
                                             String message) {
        return new BattleFailureException(
                Kind.ROBOT_FAULT, index, reason, message);
    }

    static BattleFailureException unattributable(String reason,
                                                 String message) {
        return new BattleFailureException(
                Kind.UNATTRIBUTABLE_AFTER_START, -1, reason, message);
    }

    static BattleFailureException unattributable(String reason,
                                                 String message,
                                                 Throwable cause) {
        return new BattleFailureException(
                Kind.UNATTRIBUTABLE_AFTER_START, -1, reason, message, cause);
    }

    Kind kind() {
        return kind;
    }

    int faultRobotIndex() {
        return faultRobotIndex;
    }

    /** Short machine-readable reason stored on the forfeit result. */
    String reason() {
        return reason;
    }
}
