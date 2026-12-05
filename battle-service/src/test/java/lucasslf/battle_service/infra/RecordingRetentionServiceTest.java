package lucasslf.battle_service.infra;

import lucasslf.battle_service.infra.RecordingStore.RecordingInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecordingRetentionServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-02T00:00:00Z");

    /** In-memory store recording list/delete calls. */
    private static class FakeStore implements RecordingStore {
        List<RecordingInfo> recordings = new ArrayList<>();
        List<UUID> deleted = new ArrayList<>();

        @Override
        public void write(UUID battleId, List<String> events) {
        }

        @Override
        public Stream<String> readLines(UUID battleId) {
            return Stream.empty();
        }

        @Override
        public boolean exists(UUID battleId) {
            return false;
        }

        @Override
        public void delete(UUID battleId) {
            deleted.add(battleId);
        }

        @Override
        public List<RecordingInfo> list() {
            return recordings;
        }
    }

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
        FakeStore store = new FakeStore();
        store.recordings = List.of(daysAgo(UUID.randomUUID().toString(), 90));
        RecordingRetentionService service =
                new RecordingRetentionService(store, 0, 0);
        assertEquals(0, service.prune());
        assertTrue(store.deleted.isEmpty());
    }

    @Test
    void pruneDeletesExpiredRecordingsOnly() {
        UUID oldBattle = UUID.randomUUID();
        UUID newBattle = UUID.randomUUID();
        FakeStore store = new FakeStore();
        store.recordings = List.of(
                new RecordingInfo(oldBattle.toString(),
                        Instant.now().minus(Duration.ofDays(90))),
                new RecordingInfo(newBattle.toString(), Instant.now()));

        RecordingRetentionService service =
                new RecordingRetentionService(store, 30, 500);
        assertEquals(1, service.prune());
        assertEquals(List.of(oldBattle), store.deleted);
    }

    @Test
    void pruneWorksAgainstFilesystemStore(@TempDir Path dir)
            throws Exception {
        FileSystemRecordingStore store = new FileSystemRecordingStore(dir);
        UUID oldBattle = UUID.randomUUID();
        UUID newBattle = UUID.randomUUID();
        store.write(oldBattle, List.of("{\"type\":\"battle_started\"}"));
        store.write(newBattle, List.of("{\"type\":\"battle_started\"}"));
        Path oldFile = dir.resolve(
                "recordings/" + oldBattle + ".jsonl.gz");
        Files.setLastModifiedTime(oldFile, FileTime.from(
                Instant.now().minus(Duration.ofDays(90))));

        RecordingRetentionService service =
                new RecordingRetentionService(store, 30, 500);
        assertEquals(1, service.prune());
        assertFalse(store.exists(oldBattle));
        assertTrue(store.exists(newBattle));
    }

    /** #162: quarantined recordings are pruned under their own
     * policy instead of accumulating forever. */
    @Test
    void pruneDeletesExpiredQuarantine(@TempDir Path dir)
            throws Exception {
        FileSystemRecordingStore store = new FileSystemRecordingStore(dir);
        UUID oldBattle = UUID.randomUUID();
        UUID newBattle = UUID.randomUUID();
        Path recording = dir.resolve("recording.jsonl");
        Files.writeString(recording, "{\"type\":\"battle_started\"}\n");
        store.quarantine(oldBattle, recording);
        store.quarantine(newBattle, recording);
        Files.setLastModifiedTime(
                dir.resolve("quarantine/" + oldBattle + ".jsonl.gz"),
                FileTime.from(Instant.now().minus(Duration.ofDays(120))));

        RecordingRetentionService service =
                new RecordingRetentionService(store, 30, 500, 90, 100);
        service.prune();
        assertEquals(1, store.listQuarantine().size());
        assertEquals(newBattle.toString(),
                store.listQuarantine().get(0).battleId());
    }
}
