package lucasslf.battle_service.infra;

import java.util.UUID;

/**
 * Durable started-marker for battles (no-reroll fence).
 *
 * <p>The in-memory fence in BattleManager dies with the runner
 * process: with durable BattleCreated acks, a runner recreated
 * by a deploy gets unacked battles redelivered — including one
 * that had already started when the old runner died. Re-running
 * it would reroll a started battle (fresh seed), which forfeit
 * semantics forbid. The marker is claimed atomically when
 * execution starts and survives the process, so a redelivery
 * after start forfeits instead of re-running.
 *
 * <p>An infra failure before start releases the marker, so the
 * bounded retry (attempt+1) can claim it. Implementations throw
 * on store failure; callers fail closed (no marker, no battle).
 */
public interface StartedBattleStore {

    /** True when a started (not released) marker exists. */
    boolean isStarted(UUID battleId);

    /**
     * Atomically claim the marker for this attempt: true when
     * this caller won (no marker, or a released marker from a
     * lower attempt), false when the battle already started.
     */
    boolean claim(UUID battleId, int attempt);

    /**
     * Release this attempt's marker after an infra failure
     * before start, so attempt+1 may claim it. No-op when the
     * marker belongs to another attempt.
     */
    void release(UUID battleId, int attempt);
}
