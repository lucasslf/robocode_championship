package lucasslf.battle_service.infra;

import lucasslf.battle_engine.recording.RecordingWriter;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A {@link RecordingWriter} that buffers a battle's recording events
 * in memory and hands them to a {@link RecordingStore} as one batch
 * when the battle ends. Buffering (instead of writing to Mongo live)
 * keeps the store off the battle's critical path: {@code writeEvent}
 * can never throw, and the store's own failure handling (log and move
 * on) runs after the results are computed, so a recording failure
 * cannot lose the BattleFinished event.
 *
 * <p>A 50-round recording is tens of thousands of lines (tens of MB
 * at most); buffering it is cheaper than one Mongo round-trip per
 * event.
 */
public final class BufferingRecordingWriter implements RecordingWriter {

    private final UUID battleId;
    private final RecordingStore store;
    private final List<String> events = new ArrayList<>();

    public BufferingRecordingWriter(UUID battleId, RecordingStore store) {
        this.battleId = battleId;
        this.store = store;
    }

    @Override
    public synchronized void writeEvent(String json) {
        events.add(json);
    }

    @Override
    public void close() {
        store.write(battleId, List.copyOf(events));
    }
}
