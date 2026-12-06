package lucasslf.battle_service.infra;

import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Date;
import java.util.UUID;

/**
 * Mongo {@link StartedBattleStore}: collection
 * {@code battle_started_markers}, one document per battle
 * {@code {_id: battleId, attempt, state: started|released,
 * startedAt}}. Claim is insert-or-CAS, so exactly one runner
 * wins even across replicas/restarts. Markers TTL-expire after
 * 7 days — far beyond any battle/redelivery horizon.
 */
@Component
@lucasslf.battle_service.RunnerRole
public class MongoStartedBattleStore implements StartedBattleStore {

    private static final Logger log =
            LoggerFactory.getLogger(MongoStartedBattleStore.class);

    static final String COLLECTION = "battle_started_markers";

    private final MongoTemplate mongoTemplate;

    public MongoStartedBattleStore(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @jakarta.annotation.PostConstruct
    void ensureIndexes() {
        try {
            mongoTemplate.indexOps(COLLECTION).ensureIndex(
                    new Index().on("startedAt", Sort.Direction.ASC)
                            .expire(Duration.ofDays(7)));
        } catch (Exception e) {
            // TTL is housekeeping; claim correctness does not
            // depend on it. Loud, not fatal.
            log.error("Failed to ensure started-marker TTL index: "
                    + e);
        }
    }

    @Override
    public boolean isStarted(UUID battleId) {
        Document doc = mongoTemplate.findOne(
                Query.query(Criteria.where("_id")
                        .is(battleId.toString())
                        .and("state").is("started")),
                Document.class, COLLECTION);
        return doc != null;
    }

    @Override
    public boolean claim(UUID battleId, int attempt) {
        try {
            mongoTemplate.insert(new Document("_id",
                    battleId.toString())
                    .append("attempt", attempt)
                    .append("state", "started")
                    .append("startedAt", new Date()), COLLECTION);
            return true;
        } catch (DuplicateKeyException e) {
            // Marker exists: claim only a released marker from a
            // lower attempt (infra-before-start retry), via CAS
            // so concurrent claims still produce one winner.
            UpdateResult result = mongoTemplate.updateFirst(
                    Query.query(Criteria.where("_id")
                            .is(battleId.toString())
                            .and("state").is("released")
                            .and("attempt").lt(attempt)),
                    new Update().set("state", "started")
                            .set("attempt", attempt)
                            .set("startedAt", new Date()),
                    COLLECTION);
            return result.getModifiedCount() == 1;
        }
    }

    @Override
    public void release(UUID battleId, int attempt) {
        mongoTemplate.updateFirst(
                Query.query(Criteria.where("_id")
                        .is(battleId.toString())
                        .and("state").is("started")
                        .and("attempt").is(attempt)),
                new Update().set("state", "released"),
                COLLECTION);
    }
}
