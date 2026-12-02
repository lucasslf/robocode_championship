package lucasslf.battle_service.infra;

import com.mongodb.client.result.DeleteResult;
import lucasslf.battle_service.infra.RecordingRetentionService.RecordingInfo;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.data.mongodb.core.query.Query;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RecordingRetentionServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-02T00:00:00Z");

    @Mock
    MongoTemplate mongoTemplate;

    private static RecordingInfo daysAgo(String battleId, long days) {
        return new RecordingInfo(battleId, NOW.minus(Duration.ofDays(days)));
    }

    @Test
    void selectExpiredByAge() {
        List<RecordingInfo> recordings = List.of(
                daysAgo("old", 31), daysAgo("edge", 30), daysAgo("new", 1));
        assertEquals(List.of("old"),
                RecordingRetentionService.selectExpired(
                        recordings, NOW, 30, 0));
    }

    @Test
    void selectExpiredByCountKeepsNewest() {
        List<RecordingInfo> recordings = List.of(
                daysAgo("a", 3), daysAgo("b", 2), daysAgo("c", 1));
        assertEquals(List.of("a"),
                RecordingRetentionService.selectExpired(
                        recordings, NOW, 0, 2));
    }

    @Test
    void selectExpiredCombinesRulesWithoutDuplicates() {
        List<RecordingInfo> recordings = List.of(
                daysAgo("a", 90), daysAgo("b", 80),
                daysAgo("c", 2), daysAgo("d", 1));
        assertEquals(List.of("a", "b"),
                RecordingRetentionService.selectExpired(
                        recordings, NOW, 30, 3));
    }

    @Test
    void bothKnobsZeroDisablesRetention() {
        RecordingRetentionService service =
                new RecordingRetentionService(mongoTemplate, 0, 0);
        assertEquals(0, service.prune());
        verify(mongoTemplate, never()).aggregate(
                any(Aggregation.class), any(String.class), eq(Document.class));
    }

    @Test
    void pruneDeletesExpiredRecordingsOnly() {
        List<Document> grouped = List.of(
                new Document("_id", "old-battle")
                        .append("createdAt",
                                Date.from(NOW.minus(Duration.ofDays(90)))),
                new Document("_id", "new-battle")
                        .append("createdAt", Date.from(Instant.now())));
        when(mongoTemplate.aggregate(
                any(Aggregation.class),
                eq(MongoRecordingStore.COLLECTION), eq(Document.class)))
                .thenReturn(new AggregationResults<>(grouped, new Document()));
        when(mongoTemplate.remove(any(Query.class),
                eq(MongoRecordingStore.COLLECTION)))
                .thenReturn(DeleteResult.acknowledged(12345));

        RecordingRetentionService service =
                new RecordingRetentionService(mongoTemplate, 30, 500);
        assertEquals(1, service.prune());

        ArgumentCaptor<Query> query = ArgumentCaptor.forClass(Query.class);
        verify(mongoTemplate).remove(
                query.capture(), eq(MongoRecordingStore.COLLECTION));
        String queryJson = query.getValue().getQueryObject().toJson();
        assertTrue(queryJson.contains("old-battle"), queryJson);
        assertTrue(!queryJson.contains("new-battle"), queryJson);
    }
}
