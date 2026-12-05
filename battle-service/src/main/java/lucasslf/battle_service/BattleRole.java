package lucasslf.battle_service;

import java.util.Locale;

/**
 * Battle-runner slice 4: one image, two roles, selected by the
 * {@code BATTLE_ROLE} environment variable.
 *
 * <ul>
 *   <li>{@code runner} — consumes BattleCreated/RobotCreated, runs
 *       sandbox battles, publishes BattleFinished, writes
 *       recordings. No web server. Horizontally scalable: replicas
 *       share the {@code battle-service} Kafka consumer group and
 *       split the battles topic's partitions.</li>
 *   <li>{@code api} — serves the recording HTTP API and runs the
 *       recording-retention job. Does not consume battles, so it
 *       can never double-run one.</li>
 *   <li>{@code all} (default when unset) — the previous all-in-one
 *       behavior, for dev/tests/smoke without compose role wiring.</li>
 * </ul>
 */
public enum BattleRole {
    RUNNER,
    API,
    ALL;

    public boolean runsBattles() {
        return this == RUNNER || this == ALL;
    }

    public boolean servesApi() {
        return this == API || this == ALL;
    }

    /** Parse BATTLE_ROLE; unset/blank means ALL. Unknown fails fast. */
    public static BattleRole from(String value) {
        if (value == null || value.isBlank()) {
            return ALL;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "runner" -> RUNNER;
            case "api" -> API;
            case "all" -> ALL;
            default -> throw new IllegalArgumentException(
                    "Unknown BATTLE_ROLE '" + value
                            + "' (expected runner, api, or all)");
        };
    }

    public static BattleRole fromEnv() {
        return from(System.getenv("BATTLE_ROLE"));
    }
}
