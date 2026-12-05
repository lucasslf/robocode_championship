package lucasslf.battle_engine.protocol;

import java.util.List;
import java.util.Objects;

/**
 * Handshake messages (docs/phase2-design.md sections 3.1-3.2).
 *
 * <p>The robot's runtime kind, identity, and display name are
 * assigned by the supervisor from the signed request, never
 * self-declared: {@link RobotHello} carries only the chosen
 * protocol version and a shim/SDK version string that is recorded
 * for debugging and trusted for nothing. {@link EngineHello} config
 * is exactly what {@code getBattleFieldWidth()} and friends
 * legitimately expose today, no more — no seed, battleId, lease,
 * or platform URLs.
 *
 * <p>Remaining lifecycle frames ({@code round_start},
 * {@code round_end}, {@code battle_end}) are slice 2: their results
 * payload shape is not specified in the design yet and is not
 * invented here.
 */
public final class Hello {

    private Hello() {
    }

    /** Engine to robot: protocol offer, own name, legitimate config. */
    public record EngineHello(List<ProtocolVersion> offered,
                              String displayName, Config config) {

        public EngineHello {
            offered = List.copyOf(
                    Objects.requireNonNull(offered, "offered"));
            if (offered.isEmpty()) {
                throw new IllegalArgumentException(
                        "offered protocol versions must not be empty");
            }
            Objects.requireNonNull(displayName, "displayName");
            Objects.requireNonNull(config, "config");
        }
    }

    /** The legitimate battle config a robot may know. */
    public record Config(int battlefieldWidth, int battlefieldHeight,
                         int rounds, double gunCoolingRate,
                         double robotSize, int sentryBorderSize,
                         boolean hideEnemyNames, int turnBudgetMillis) {

        public Config {
            if (battlefieldWidth <= 0 || battlefieldHeight <= 0
                    || rounds <= 0 || sentryBorderSize < 0
                    || turnBudgetMillis <= 0
                    || !Double.isFinite(gunCoolingRate)
                    || !Double.isFinite(robotSize)) {
                throw new IllegalArgumentException(
                        "invalid hello config values");
            }
        }
    }

    /** Robot to engine: chosen version + untrusted SDK/shim version. */
    public record RobotHello(ProtocolVersion protocol,
                             String sdkVersion) {

        public RobotHello {
            Objects.requireNonNull(protocol, "protocol");
            Objects.requireNonNull(sdkVersion, "sdkVersion");
        }
    }
}
