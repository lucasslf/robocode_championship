package lucasslf.battle_service.infra;

import org.bson.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoTemplate;
import jakarta.annotation.PostConstruct;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/**
 * Stores battle recordings in MongoDB (collection
 * {@code battle_recordings}), one document per event:
 * {@code {battleId, seq, type, round, createdAt, event}}. One document per event, rather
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
@lucasslf.battle_service.RunnerRole
public class MongoRecordingStore implements RecordingStore {

    static final String COLLECTION = "battle_recordings";
    private static final int BATCH_SIZE = 1000;

    @Autowired
    MongoTemplate mongoTemplate;

    @PostConstruct
    void ensureIndexes() {
        try {
            mongoTemplate.indexOps(COLLECTION).ensureIndex(
                    new Index().on("battleId", Sort.Direction.ASC)
                            .on("type", Sort.Direction.ASC)
                            .on("round", Sort.Direction.ASC)
                            .on("seq", Sort.Direction.ASC));
        } catch (Exception e) {
            System.err.println("Failed to ensure recording index: " + e);
        }
    }

    /** Event type from the engine's fixed-order JSON prefix. */
    static String eventType(String event) {
        String prefix = "{\"type\":\"";
        if (!event.startsWith(prefix)) return null;
        int end = event.indexOf('"', prefix.length());
        return end < 0 ? null : event.substring(prefix.length(), end);
    }

    /** Round from the event JSON, or null when it has none. */
    static Integer eventRound(String event) {
        int at = event.indexOf("\"round\":");
        if (at < 0) return null;
        int start = at + "\"round\":".length();
        int end = start;
        while (end < event.length()
                && Character.isDigit(event.charAt(end))) end++;
        if (end == start) return null;
        try {
            return Integer.parseInt(event.substring(start, end));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public void store(UUID battleId, List<String> events) {
        try {
            // Idempotent: a re-executed battle replaces its previous
            // recording instead of interleaving two timelines under
            // overlapping seq numbers.
            mongoTemplate.remove(
                    new Query(Criteria.where("battleId")
                            .is(battleId.toString())),
                    COLLECTION);
            List<Document> batch = new ArrayList<>(BATCH_SIZE);
            // One timestamp per recording: retention pruning keys off
            // it (see RecordingRetentionService).
            Date createdAt = Date.from(Instant.now());
            int seq = 0;
            for (String event : events) {
                Document doc = new Document("battleId", battleId.toString())
                        .append("seq", seq++)
                        .append("createdAt", createdAt)
                        .append("event", event);
                String type = eventType(event);
                if (type != null) doc.append("type", type);
                Integer round = eventRound(event);
                if (round != null) doc.append("round", round);
                batch.add(doc);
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
