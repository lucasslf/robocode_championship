package lucasslf.battle_engine.protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Robot-to-engine per-turn intent (docs/phase2-design.md section
 * 3.4): the robot's command-state changes for one turn, replying to
 * exactly one {@link TurnFrame} (echoed {@code seq} + {@code nonce}).
 *
 * <p>Presence semantics are the whole contract. Every command field
 * is nullable: {@code null} means <em>absent</em> (the engine's
 * remaining value / latch is unchanged and keeps decrementing under
 * physics); a present value <em>replaces</em> it, effective this
 * turn — the existing {@code setAhead}/{@code setTurn*} replace
 * semantics. Absence is not zero; zero is a value, and sending it
 * stops the motion.
 *
 * <p>Angles ({@code turnBody}/{@code turnGun}/{@code turnRadar},
 * {@code maxTurnRate}) are radians on the wire. {@code fire} has
 * deliberately no heading field: the engine derives heading from
 * {@link FireMode}, so a robot cannot fire sideways without turning
 * its gun. At most one shot per turn.
 *
 * <p>{@code colors}/{@code paint}/{@code debug} are cosmetic
 * capture bounded as recording schema v2 bounds them (paint 100 ops
 * per turn, text/debug 128 chars, 32 debug entries); excess is
 * dropped by the codec, not a violation. Per-battle paint totals
 * remain the supervisor's accounting (slice 2).
 *
 * <p>{@code stop(true)} is the latch only; emulating
 * {@code stop(overwrite=true)} is the shim's job (send zero
 * move/turns alongside), so the wire has one way to clear motion.
 */
public record Intent(long seq, String nonce,
                     Double move, Double turnBody, Double turnGun,
                     Double turnRadar, Fire fire,
                     Boolean stop, Boolean resume,
                     Boolean adjustGunForBodyTurn,
                     Boolean adjustRadarForGunTurn,
                     Boolean adjustRadarForBodyTurn,
                     Double maxVelocity, Double maxTurnRate,
                     Boolean rescan,
                     Map<String, String> colors,
                     List<Map<String, Object>> paint,
                     Map<String, String> debug) {

    public Intent {
        if (seq < 0) {
            throw new IllegalArgumentException("seq must be >= 0");
        }
        Objects.requireNonNull(nonce, "nonce");
        if (Boolean.TRUE.equals(stop) && Boolean.TRUE.equals(resume)) {
            throw new IllegalArgumentException(
                    "stop and resume cannot both be true");
        }
        // Order-preserving copies: encode order (and which debug
        // entries survive the cap) must be deterministic.
        colors = colors == null ? null : Collections.unmodifiableMap(
                new LinkedHashMap<>(colors));
        paint = paint == null ? null : List.copyOf(paint);
        debug = debug == null ? null : Collections.unmodifiableMap(
                new LinkedHashMap<>(debug));
    }

    /** An intent that changes nothing (all command fields absent). */
    public static Intent empty(long seq, String nonce) {
        return new Intent(seq, nonce, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                null, null, null);
    }

    /**
     * One queued shot. {@code power} is clamped to the rules range
     * by {@link IntentGate} exactly as the API clamps today; a shot
     * the gun-heat/energy check refuses is refused by the engine and
     * reported through the absence of bullet events, as today.
     */
    public record Fire(double power, FireMode mode) {

        public Fire {
            if (!Double.isFinite(power)) {
                throw new IllegalArgumentException(
                        "fire power must be finite");
            }
            Objects.requireNonNull(mode, "mode");
        }
    }

    /** How the engine derives the bullet heading (section 3.4). */
    public enum FireMode {
        /** Gun heading at the start of the turn. */
        GUN("gun"),
        /**
         * Body heading + scan bearing. Granted only when every
         * probe-proven basic-robot condition holds in engine state
         * (see {@link IntentGate}); otherwise a protocol violation.
         */
        SCAN_ASSIST("scan_assist");

        private final String wireName;

        FireMode(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        static FireMode fromWireName(String name)
                throws ProtocolViolationException {
            for (FireMode mode : values()) {
                if (mode.wireName.equals(name)) {
                    return mode;
                }
            }
            throw new ProtocolViolationException(
                    "unknown fire mode \"" + name + "\"");
        }
    }
}
