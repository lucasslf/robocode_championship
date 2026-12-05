package lucasslf.battle_engine.protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Engine-to-robot per-turn frame (docs/phase2-design.md section
 * 3.3): the robot's complete legitimate view for one turn. Angles
 * are radians, the engine's native unit; degree conversion is an
 * SDK/shim presentation concern.
 *
 * <p>{@code seq} is monotonic per robot per battle and {@code nonce}
 * is unpredictable per turn; the replying {@link Intent} must echo
 * both (enforced by {@link IntentGate}), which kills pre-sent
 * intents. The seed, opponent identity beyond what the game API
 * exposes, and platform internals never appear in this frame.
 *
 * <p>Not wired into the Phase 1 battle path: nothing in the ranked
 * engine constructs or sends this yet (slice 2 does, behind the
 * per-robot sandbox). Until then this is conformance surface only
 * and carries no trust claim.
 */
public record TurnFrame(long seq, String nonce, int round, long turn,
                        Status status, List<Event> events) {

    public TurnFrame {
        if (seq < 0) {
            throw new IllegalArgumentException("seq must be >= 0");
        }
        Objects.requireNonNull(nonce, "nonce");
        Objects.requireNonNull(status, "status");
        events = List.copyOf(Objects.requireNonNull(events, "events"));
    }

    /**
     * Status snapshot, mirroring {@code robocode.RobotStatus} field
     * for field (the snapshot is this field; there is no separate
     * {@code status} entry in {@link #events}).
     */
    public record Status(double energy, double x, double y,
                         double heading, double gunHeading,
                         double radarHeading, double velocity,
                         double bodyTurnRemaining,
                         double gunTurnRemaining,
                         double radarTurnRemaining,
                         double distanceRemaining, double gunHeat,
                         int others, int numSentries,
                         int roundNum, int numRounds) {

        public Status {
            double[] doubles = {energy, x, y, heading, gunHeading,
                    radarHeading, velocity, bodyTurnRemaining,
                    gunTurnRemaining, radarTurnRemaining,
                    distanceRemaining, gunHeat};
            for (double value : doubles) {
                if (!Double.isFinite(value)) {
                    throw new IllegalArgumentException(
                            "status values must be finite");
                }
            }
        }
    }

    /**
     * One queued event since the robot's last turn, in the engine's
     * canonical order, with exactly the fields the current API
     * exposes (section 3.3 table). The per-type field schema is
     * enforced by {@link ProtocolCodec} on both encode and decode;
     * {@code fields} values are {@link String}, {@link Double},
     * {@link Long}, or {@link Boolean}. A robot never receives
     * opponent position/energy except through {@code scanned} /
     * {@code hit_robot} — radar remains the only sensor.
     */
    public record Event(String type, long time,
                        Map<String, Object> fields) {

        public Event {
            Objects.requireNonNull(type, "type");
            fields = Collections.unmodifiableMap(new LinkedHashMap<>(
                    Objects.requireNonNull(fields, "fields")));
        }
    }
}
