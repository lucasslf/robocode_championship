package lucasslf.battle_service.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationOperation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Legacy recording store: MongoDB collection
 * {@code battle_recordings}, one document per event:
 * {@code {battleId, seq, type, round, createdAt, event}}. One
 * document per event, rather than one document per battle, because
 * a full 50-round recording is tens of thousands of lines and
 * would not fit MongoDB's 16 MB document limit.
 *
 * <p>Slice 6 moved new recordings to object storage (gzipped
 * JSONL); this store remains as the read fallback for recordings
 * written before the switch, and as the whole store when
 * {@code RECORDING_STORE=mongo}. Writes are batched (1000 events
 * per insert) and best-effort: any failure is logged and
 * swallowed — a recording must never fail a battle or lose its
 * BattleFinished event.
 */
public class MongoRecordingStore implements RecordingStore {

    private static final Logger log =
            LoggerFactory.getLogger(MongoRecordingStore.class);

    static final String COLLECTION = "battle_recordings";
    private static final int BATCH_SIZE = 1000;
    private static final String QUARANTINE_PREFIX = "quarantine:";

    private final MongoTemplate mongoTemplate;

    public MongoRecordingStore(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Override
    public String name() {
        return "mongo";
    }

    void ensureIndexes() {
        try {
            mongoTemplate.indexOps(COLLECTION).ensureIndex(
                    new Index().on("battleId", Sort.Direction.ASC)
                            .on("type", Sort.Direction.ASC)
                            .on("round", Sort.Direction.ASC)
                            .on("seq", Sort.Direction.ASC));
        } catch (Exception e) {
            log.error("Failed to ensure recording index: " + e);
        }
    }

    /** Event type from the engine's fixed-order JSON prefix. */
    public static String eventType(String event) {
        String prefix = "{\"type\":\"";
        if (!event.startsWith(prefix)) return null;
        int end = event.indexOf('"', prefix.length());
        return end < 0 ? null : event.substring(prefix.length(), end);
    }

    /** Round from the event JSON, or null when it has none. */
    public static Integer eventRound(String event) {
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
    public void write(UUID battleId, List<String> events) {
        writeDocs(battleId.toString(), events.stream());
    }

    @Override
    public void quarantine(UUID battleId, Path recordingFile) {
        // No object storage in mongo mode: quarantined events live
        // under a quarantine:-prefixed battleId, invisible to
        // replay and retention listing.
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(
                        RecordingStore.openNoFollow(recordingFile),
                        StandardCharsets.UTF_8))) {
            writeDocs(QUARANTINE_PREFIX + battleId, reader.lines());
        } catch (IOException e) {
            log.error("Failed to quarantine recording for "
                    + "battle " + battleId + ": " + e);
        }
    }

    private void writeDocs(String battleId, Stream<String> events) {
        try {
            // Idempotent: a re-executed battle replaces its previous
            // recording instead of interleaving two timelines under
            // overlapping seq numbers.
            mongoTemplate.remove(
                    new Query(Criteria.where("battleId").is(battleId)),
                    COLLECTION);
            List<Document> batch = new ArrayList<>(BATCH_SIZE);
            // One timestamp per recording: retention pruning keys
            // off it.
            Date createdAt = Date.from(Instant.now());
            int[] seq = {0};
            events.forEach(event -> {
                Document doc = new Document("battleId", battleId)
                        .append("seq", seq[0]++)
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
            });
            if (!batch.isEmpty()) {
                mongoTemplate.insert(batch, COLLECTION);
            }
        } catch (Exception e) {
            // Best-effort by design: the battle result was already
            // computed by the time the recording is stored, and the
            // BattleFinished event goes out regardless.
            log.error("Failed to store recording for battle "
                    + battleId, e);
        }
    }

    @Override
    public Stream<String> readLines(UUID battleId) {
        Query query = new Query(Criteria.where("battleId")
                .is(battleId.toString()))
                .with(Sort.by(Sort.Direction.ASC, "seq"));
        query.fields().include("event").exclude("_id");
        return mongoTemplate.stream(query, Document.class, COLLECTION)
                .map(doc -> doc.getString("event"));
    }

    @Override
    public boolean exists(UUID battleId) {
        return mongoTemplate.exists(
                new Query(Criteria.where("battleId")
                        .is(battleId.toString())),
                COLLECTION);
    }

    @Override
    public void delete(UUID battleId) {
        mongoTemplate.remove(
                new Query(Criteria.where("battleId")
                        .is(battleId.toString())),
                COLLECTION);
    }

    @Override
    public void deleteQuarantine(UUID battleId) {
        mongoTemplate.remove(
                new Query(Criteria.where("battleId")
                        .is(QUARANTINE_PREFIX + battleId)),
                COLLECTION);
    }

    @Override
    public List<RecordingInfo> listQuarantine() {
        return listByKind(true);
    }

    @Override
    public List<RecordingInfo> list() {
        return listByKind(false);
    }

    private List<RecordingInfo> listByKind(boolean quarantine) {
        // Earliest event time per battle; legacy documents without
        // createdAt fall back to their ObjectId timestamp ($toDate).
        // Raw pipeline stages: the typed aggregation DSL has no
        // clean spelling for $ifNull with a $toDate fallback.
        AggregationOperation group = context -> new Document("$group",
                new Document("_id", "$battleId")
                        .append("createdAt", new Document("$min",
                                new Document("$ifNull", List.of(
                                        "$createdAt",
                                        new Document("$toDate", "$_id"))))));
        AggregationOperation sort = context -> new Document("$sort",
                new Document("createdAt", 1));
        Aggregation aggregation = Aggregation.newAggregation(group, sort);
        AggregationResults<Document> results = mongoTemplate.aggregate(
                aggregation, COLLECTION, Document.class);
        List<RecordingInfo> recordings = new ArrayList<>();
        for (Document doc : results.getMappedResults()) {
            String battleId = String.valueOf(doc.get("_id"));
            boolean quarantined =
                    battleId.startsWith(QUARANTINE_PREFIX);
            if (quarantined != quarantine) {
                continue;
            }
            if (quarantined) {
                battleId = battleId.substring(
                        QUARANTINE_PREFIX.length());
            }
            Object createdAt = doc.get("createdAt");
            Instant instant = createdAt instanceof Date date
                    ? date.toInstant() : Instant.EPOCH;
            recordings.add(new RecordingInfo(battleId, instant));
        }
        return recordings;
    }
}
