package lucasslf.battle_service.infra;

import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MongoStartedBattleStoreTest {

    private final MongoTemplate mongo = mock(MongoTemplate.class);
    private final MongoStartedBattleStore store =
            new MongoStartedBattleStore(mongo);
    private final UUID battleId = UUID.randomUUID();

    @Test
    void claimInsertsMarkerWhenAbsent() {
        assertTrue(store.claim(battleId, 1));
        verify(mongo).insert(any(Document.class),
                eq(MongoStartedBattleStore.COLLECTION));
    }

    @Test
    void claimLosesWhenAlreadyStarted() {
        when(mongo.insert(any(Document.class), anyString()))
                .thenThrow(new DuplicateKeyException("dup"));
        when(mongo.updateFirst(any(Query.class), any(Update.class),
                anyString()))
                .thenReturn(UpdateResult.acknowledged(0, 0L, null));

        assertFalse(store.claim(battleId, 1));
    }

    @Test
    void claimWinsReleasedMarkerForHigherAttempt() {
        when(mongo.insert(any(Document.class), anyString()))
                .thenThrow(new DuplicateKeyException("dup"));
        when(mongo.updateFirst(any(Query.class), any(Update.class),
                anyString()))
                .thenReturn(UpdateResult.acknowledged(1, 1L, null));

        assertTrue(store.claim(battleId, 2));
    }
}
