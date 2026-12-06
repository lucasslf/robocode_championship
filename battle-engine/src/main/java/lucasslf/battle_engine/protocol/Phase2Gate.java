package lucasslf.battle_engine.protocol;

import java.util.Map;
import java.util.Set;

/**
 * Kill-switch for every Phase 2 (out-of-process robot) path
 * (docs/phase2-design.md): {@code PHASE2_ROBOTS_ENABLED}, default
 * {@code false}.
 *
 * <p>While the flag is off, no Phase 2 path is reachable: every
 * public entry point of this package that could put a robot on the
 * per-turn protocol — {@link FrameCodec}, {@link ProtocolCodec},
 * {@link IntentGate}, and {@link ProtocolVersion#negotiate} —
 * calls {@link #requireEnabled()} first and fails closed with
 * {@link IllegalStateException}. The inert data records
 * ({@link Hello}, {@link TurnFrame}, {@link Intent}) stay
 * constructible, but with the codec and gate blocked they cannot
 * be encoded, sent, decoded, or accepted, so they are not a path.
 * Cleanup ({@link IntentGate#expire()}, {@link IntentGate#close()})
 * is deliberately ungated so shutdown always works.
 *
 * <p>Only {@code true}/{@code 1}/{@code yes}/{@code on}
 * (trimmed, case-insensitive) enable Phase 2. Unset, empty,
 * {@code false}/{@code 0}/{@code no}/{@code off}, and any invalid
 * value (a typo in a deploy) all keep it off — a misconfigured
 * deploy fails closed instead of silently opening Phase 2, the
 * same rule as robot-service's {@code REGISTRATION_INVITE_REQUIRED}.
 * There is no system-property or other in-process override: the
 * environment is the single source of truth, so robot code (which
 * cannot set the supervisor's environment) can never flip it.
 *
 * <p>Enabling the flag today only unblocks this codec/gate surface
 * (slice 1) and, in robot-service, storing a protocol_version
 * declaration on a Java jar (Phase 1.5,
 * docs/phase-1.5-agentic.md); it does not wire Phase 2 into
 * battles or scheduling, and it changes no Phase 1 behaviour
 * either way. Later slices must check this same flag in their
 * own service before adding a Phase 2 path there (scheduling
 * in championship-service, supervisor spawn in battle-runner),
 * and the supervisor must pass
 * {@code PHASE2_ROBOTS_ENABLED=true} explicitly into a robot
 * sandbox only when enabled — the scrubbed sandbox environment
 * otherwise keeps the protocol blocked inside the sandbox too.
 * A blocked Phase 2 battle must never fall back to the in-JVM
 * Phase 1 path as ranked (design hard gate).
 */
public final class Phase2Gate {

    /** Environment variable that enables Phase 2 robots. */
    public static final String ENV_VAR = "PHASE2_ROBOTS_ENABLED";

    // Only these values open Phase 2; anything else (unset, empty,
    // or a typo) keeps the kill-switch on.
    private static final Set<String> ENABLED_VALUES =
            Set.of("true", "1", "yes", "on");

    private Phase2Gate() {
    }

    /** Whether Phase 2 robots are enabled in this process. */
    public static boolean enabled() {
        return enabledFrom(System.getenv());
    }

    /**
     * Whether {@code env} enables Phase 2 robots. Split from
     * {@link #enabled()} so the parsing rule is testable without
     * mutating the process environment (which Java cannot do).
     */
    public static boolean enabledFrom(Map<String, String> env) {
        String raw = env.get(ENV_VAR);
        return raw != null
                && ENABLED_VALUES.contains(raw.strip().toLowerCase());
    }

    /**
     * Fails closed unless Phase 2 robots are enabled. Called at
     * the top of every public Phase 2 entry point in this package.
     *
     * @throws IllegalStateException when the kill-switch is off;
     *         deliberately not a {@link ProtocolViolationException}
     *         (that is an attributable robot fault) and not an
     *         {@link IllegalArgumentException} (trusted-side bug
     *         the codec wraps), so a blocked path can never be
     *         mistaken for either.
     */
    public static void requireEnabled() {
        if (!enabled()) {
            throw new IllegalStateException(
                    "Phase 2 robots are disabled (" + ENV_VAR
                            + " is not true); refusing to use the "
                            + "Phase 2 protocol path");
        }
    }
}
