package lucasslf.battle_service.infra;

import org.bson.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/**
 * Stores battle recordings in MongoDB (collection
 * {@code battle_recordings}), one document per event:
 * {@code {battleId, seq, createdAt, event}}. One document per event, rather
 * than one document per battle, because a full 50-round recording
 * is tens of thousands of lines and would not fit MongoDB's 16 MB
 * document limit. Readers replay a battle by querying
 * {@code battleId} ordered by {@code seq} (see the engine's
 * {@code RecordingReader}).
 *
 * <p>Writes are batched (1000 events per insert) and best-effort:
 * any failure is logged and swallowed — a recording must never fail
 * a battle or lose its BattleFinished event.
 */
@Component
public class MongoRecordingStore implements RecordingStore {

    static final String COLLECTION = "battle_recordings";
    private static final int BATCH_SIZE = 1000;

    @Autowired
    MongoTemplate mongoTemplate;

    @Override
    public void store(UUID battleId, List<String> events) {
        try {
            List<Document> batch = new ArrayList<>(BATCH_SIZE);
            // One timestamp per recording: retention pruning keys off
            // it (see RecordingRetentionService).
            Date createdAt = Date.from(Instant.now());
            int seq = 0;
            for (String event : events) {
                batch.add(new Document("battleId", battleId.toString())
                        .append("seq", seq++)
                        .append("createdAt", createdAt)
                        .append("event", event));
                if (batch.size() >= BATCH_SIZE) {
                    mongoTemplate.insert(batch, COLLECTION);
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) {
                mongoTemplate.insert(batch, COLLECTION);
            }
        } catch (Exception e) {
            // Best-effort by design: the battle result was already
            // computed by the time the recording is stored, and the
            // BattleFinished event goes out regardless.
            System.err.println("Failed to store recording for battle " + battleId + ": " + e);
            e.printStackTrace(System.err);
        }
    }
}
