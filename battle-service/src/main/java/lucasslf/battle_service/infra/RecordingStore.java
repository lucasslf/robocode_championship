package lucasslf.battle_service.infra;

import java.util.List;
import java.util.UUID;

/**
 * Persists a battle's recording events. Implementations must never
 * throw: a recording failure must not lose the BattleFinished event,
 * so a store that cannot write logs the failure and moves on.
 */
public interface RecordingStore {

    /** Store the recording's events for one battle, in order. */
    void store(UUID battleId, List<String> events);
}
