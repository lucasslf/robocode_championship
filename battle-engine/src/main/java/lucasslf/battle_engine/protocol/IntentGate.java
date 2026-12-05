package lucasslf.battle_engine.protocol;

import java.util.Objects;

/**
 * Trusted-side acceptance rules for one robot's intents
 * (docs/phase2-design.md sections 3.1, 3.4, 3.5). The supervisor
 * (slice 2) owns one gate per robot per battle:
 *
 * <ol>
 *   <li>{@link #expect(long, String)} when it sends a turn frame;</li>
 *   <li>{@link #accept(Intent, TurnContext)} for the reply, which
 *       checks seq/nonce (exactly one intent per seq, only after
 *       that turn was sent — pre-sent, duplicate, stale, and
 *       nonce-mismatched intents are protocol violations), checks
 *       scan-assist eligibility against engine state, and returns
 *       the <em>effective</em> intent with gameplay values clamped
 *       exactly as the Phase 1 API clamps them. The effective
 *       intent is what enters the intent log (section 7), so replay
 *       reproduces the battle that actually happened.</li>
 *   <li>{@link #expire()} when the turn budget runs out with no
 *       intent (skipped turn): a late intent for that seq is then
 *       stale and rejected if it ever arrives.</li>
 *   <li>{@link #close()} at death/battle end: any further intent is
 *       a violation.</li>
 * </ol>
 *
 * <p>Clamping is not a violation and is not flagged (section 3.4):
 * fire power to the rules range, max velocity to
 * {@code [0, Rules.MAX_VELOCITY]}, move/turn amounts to the same
 * {@code ±1_000_000} sanitize bound {@code RobotHost} applies
 * today. Values no legitimate SDK/shim can produce (non-finite,
 * wrong-typed, unknown fields) never reach this class — the codec
 * rejects them first.
 *
 * <p>Not thread-safe: one gate is driven by the supervisor's
 * per-robot turn loop.
 */
public final class IntentGate {

    /** Same sanitize bound RobotHost applies to command values. */
    static final double MAX_COMMAND_MAGNITUDE = 1_000_000.0;

    private long expectedSeq = -1;
    private String expectedNonce;
    private boolean awaitingIntent;
    private boolean closed;

    /**
     * One gate per robot per battle. Construction itself is a
     * Phase 2 entry point, so the kill-switch is checked here as
     * well as in {@link #expect} / {@link #accept} (a gate built
     * while enabled must not keep accepting if a future caller
     * ever re-reads the flag per battle).
     */
    public IntentGate() {
        Phase2Gate.requireEnabled();
    }

    /**
     * Engine-state facts the scan-assist rule depends on, all from
     * trusted state — never from the robot's claims. {@code basicRobot}
     * is what the platform recorded at upload from the artifact
     * itself (section 3.1); {@code gunRadarTogether} and
     * {@code scannedThisTurn} describe the snapshot the robot
     * decided on.
     */
    public record TurnContext(boolean basicRobot,
                              boolean gunRadarTogether,
                              boolean scannedThisTurn) {
    }

    /** Arms the gate for the turn frame just sent. */
    public void expect(long seq, String nonce) {
        Phase2Gate.requireEnabled();
        if (closed) {
            throw new IllegalStateException("gate is closed");
        }
        if (awaitingIntent) {
            throw new IllegalStateException(
                    "previous turn seq " + expectedSeq
                            + " still awaiting intent or expiry");
        }
        if (seq <= expectedSeq) {
            throw new IllegalArgumentException(
                    "seq must increase monotonically: " + seq
                            + " after " + expectedSeq);
        }
        expectedSeq = seq;
        expectedNonce = Objects.requireNonNull(nonce, "nonce");
        awaitingIntent = true;
    }

    /**
     * Validates and clamps one intent, returning the effective
     * intent. Throws {@link ProtocolViolationException} for
     * duplicate/stale/nonce-mismatched intents, intents after
     * close, and scan-assist fires whose conditions do not hold.
     */
    public Intent accept(Intent intent, TurnContext context)
            throws ProtocolViolationException {
        Phase2Gate.requireEnabled();
        Objects.requireNonNull(intent, "intent");
        Objects.requireNonNull(context, "context");
        if (closed) {
            throw new ProtocolViolationException(
                    "intent after death/battle end");
        }
        if (!awaitingIntent) {
            throw new ProtocolViolationException(
                    "intent seq " + intent.seq()
                            + " with no turn outstanding"
                            + " (duplicate, stale, or pre-sent)");
        }
        if (intent.seq() != expectedSeq) {
            throw new ProtocolViolationException(
                    "intent seq " + intent.seq() + " does not match"
                            + " outstanding turn seq " + expectedSeq);
        }
        if (!expectedNonce.equals(intent.nonce())) {
            throw new ProtocolViolationException(
                    "intent nonce does not match outstanding turn");
        }
        if (intent.fire() != null
                && intent.fire().mode() == Intent.FireMode.SCAN_ASSIST
                && !(context.basicRobot() && context.gunRadarTogether()
                        && context.scannedThisTurn())) {
            throw new ProtocolViolationException(
                    "scan_assist fire without basic-robot scan"
                            + " conditions in engine state");
        }
        awaitingIntent = false;
        expectedNonce = null;
        return clamp(intent);
    }

    /**
     * Budget exhausted with no intent: the turn is skipped and any
     * late intent for it becomes stale.
     */
    public void expire() {
        awaitingIntent = false;
        expectedNonce = null;
    }

    /** Death/battle end: no further intent is acceptable. */
    public void close() {
        closed = true;
        awaitingIntent = false;
        expectedNonce = null;
    }

    private static Intent clamp(Intent intent) {
        Intent.Fire fire = intent.fire() == null ? null
                : new Intent.Fire(
                        clamp(intent.fire().power(),
                                robocode.Rules.MIN_BULLET_POWER,
                                robocode.Rules.MAX_BULLET_POWER),
                        intent.fire().mode());
        return new Intent(intent.seq(), intent.nonce(),
                clampCommand(intent.move()),
                clampCommand(intent.turnBody()),
                clampCommand(intent.turnGun()),
                clampCommand(intent.turnRadar()),
                fire, intent.stop(), intent.resume(),
                intent.adjustGunForBodyTurn(),
                intent.adjustRadarForGunTurn(),
                intent.adjustRadarForBodyTurn(),
                intent.maxVelocity() == null ? null
                        : clamp(intent.maxVelocity(), 0,
                                robocode.Rules.MAX_VELOCITY),
                clampCommand(intent.maxTurnRate()),
                intent.rescan(), intent.colors(), intent.paint(),
                intent.debug());
    }

    private static Double clampCommand(Double value) {
        return value == null ? null
                : clamp(value, -MAX_COMMAND_MAGNITUDE,
                        MAX_COMMAND_MAGNITUDE);
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
