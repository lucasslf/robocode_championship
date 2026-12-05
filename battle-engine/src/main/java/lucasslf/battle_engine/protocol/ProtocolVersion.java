package lucasslf.battle_engine.protocol;

import java.util.Collection;
import java.util.Optional;

/**
 * Per-turn protocol version (docs/phase2-design.md section 3.1).
 * Evolution goes through versioning, not parser tolerance: unknown
 * fields are rejected, so a new field means a new minor at least.
 *
 * <p>Negotiation: the supervisor offers the set it supports; the
 * shim/SDK picks the highest common minor within a major it
 * understands. Ranked battles additionally require the chosen
 * version to be in the runner image's pinned set — that check is
 * the supervisor's (slice 2+); {@link #negotiate} only computes the
 * common version and must not be read as ranked eligibility.
 */
public record ProtocolVersion(int major, int minor)
        implements Comparable<ProtocolVersion> {

    /** The only version this slice implements. */
    public static final ProtocolVersion CURRENT = new ProtocolVersion(1, 0);

    public ProtocolVersion {
        if (major < 0 || minor < 0) {
            throw new IllegalArgumentException(
                    "protocol version must be non-negative");
        }
    }

    /**
     * Highest version present in both sets, comparing major first.
     * Empty when there is no common version (a startup failure
     * attributable to the robot side, not a downgrade path).
     */
    public static Optional<ProtocolVersion> negotiate(
            Collection<ProtocolVersion> offered,
            Collection<ProtocolVersion> supported) {
        Phase2Gate.requireEnabled();
        ProtocolVersion best = null;
        for (ProtocolVersion candidate : offered) {
            if (supported.contains(candidate)
                    && (best == null || candidate.compareTo(best) > 0)) {
                best = candidate;
            }
        }
        return Optional.ofNullable(best);
    }

    @Override
    public int compareTo(ProtocolVersion other) {
        int byMajor = Integer.compare(major, other.major);
        return byMajor != 0 ? byMajor
                : Integer.compare(minor, other.minor);
    }
}
