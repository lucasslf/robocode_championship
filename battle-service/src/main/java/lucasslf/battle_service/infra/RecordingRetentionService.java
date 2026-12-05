package lucasslf.battle_service.infra;

import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationOperation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * Recording retention (app slice 9). A 35-round recording is roughly
 * 42 MB in Mongo, so recordings cannot accumulate forever: keep the
 * recent ones, prune the rest on a schedule.
 *
 * <p>Policy, both knobs configurable and 0 = disabled:
 * {@code battle.recording.retention.keep-days} (default 30) deletes
 * recordings older than that; {@code max-recordings} (default 500)
 * keeps only the newest that many battles' recordings. A recording
 * is deleted when either rule says so. Battle results/standings live
 * in championship-service and are unaffected — only replay data goes.
 *
 * <p>Recordings written before this slice have no {@code createdAt};
 * their age falls back to the timestamp embedded in the Mongo
 * ObjectId of their earliest event document.
 */
@Component
@lucasslf.battle_service.ApiRole
public class RecordingRetentionService {

    private static final Logger log =
            LoggerFactory.getLogger(RecordingRetentionService.class);

    /** One stored recording: battle id and when it was written. */
    record RecordingInfo(String battleId, Instant createdAt) {
    }

    private final MongoTemplate mongoTemplate;
    private final long keepDays;
    private final long maxRecordings;

    @Autowired
    public RecordingRetentionService(
            MongoTemplate mongoTemplate,
            @Value("${battle.recording.retention.keep-days:30}")
            long keepDays,
            @Value("${battle.recording.retention.max-recordings:500}")
            long maxRecordings) {
        this.mongoTemplate = mongoTemplate;
        this.keepDays = keepDays;
        this.maxRecordings = maxRecordings;
    }

    @Scheduled(
            initialDelayString =
                    "${battle.recording.retention.initial-delay-ms:60000}",
            fixedDelayString =
                    "${battle.recording.retention.prune-interval-ms:3600000}")
    public void pruneScheduled() {
        try {
            prune();
        } catch (Exception e) {
            // Retention must never take the service down; the next
            // scheduled run retries.
            log.warn("Recording retention prune failed", e);
        }
    }

    /** Delete recordings outside the retention policy. Returns how
     * many battles' recordings were deleted. */
    public int prune() {
        if (keepDays <= 0 && maxRecordings <= 0) {
            return 0;
        }
        List<RecordingInfo> recordings = listRecordings();
        List<String> expired = selectExpired(
                recordings, Instant.now(), keepDays, maxRecordings);
        if (expired.isEmpty()) {
            return 0;
        }
        long deletedDocuments = mongoTemplate.remove(
                new Query(Criteria.where("battleId").in(expired)),
                MongoRecordingStore.COLLECTION).getDeletedCount();
        log.info("Recording retention: deleted {} recordings "
                        + "({} event documents), {} remain",
                expired.size(), deletedDocuments,
                recordings.size() - expired.size());
        return expired.size();
    }

    /** All recordings, oldest first. */
    List<RecordingInfo> listRecordings() {
        // Earliest event time per battle; legacy documents without
        // createdAt fall back to their ObjectId timestamp ($toDate).
        // Raw pipeline stages: the typed aggregation DSL has no clean
        // spelling for $ifNull with a $toDate fallback.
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
                aggregation, MongoRecordingStore.COLLECTION, Document.class);
        List<RecordingInfo> recordings = new ArrayList<>();
        for (Document doc : results.getMappedResults()) {
            Object createdAt = doc.get("createdAt");
            Instant instant = createdAt instanceof Date date
                    ? date.toInstant() : Instant.EPOCH;
            recordings.add(new RecordingInfo(
                    String.valueOf(doc.get("_id")), instant));
        }
        return recordings;
    }

    /**
     * Which recordings to delete, given oldest-first input: anything
     * older than keepDays, plus everything beyond the newest
     * maxRecordings. Either knob at 0 disables that rule.
     */
    static List<String> selectExpired(List<RecordingInfo> oldestFirst,
                                      Instant now,
                                      long keepDays,
                                      long maxRecordings) {
        Instant cutoff = keepDays > 0
                ? now.minus(Duration.ofDays(keepDays)) : null;
        int excess = maxRecordings > 0
                ? (int) Math.max(0, oldestFirst.size() - maxRecordings) : 0;
        List<String> expired = new ArrayList<>();
        for (int i = 0; i < oldestFirst.size(); i++) {
            RecordingInfo recording = oldestFirst.get(i);
            boolean tooOld = cutoff != null
                    && recording.createdAt().isBefore(cutoff);
            boolean beyondCap = i < excess;
            if (tooOld || beyondCap) {
                expired.add(recording.battleId());
            }
        }
        return expired;
    }
}
