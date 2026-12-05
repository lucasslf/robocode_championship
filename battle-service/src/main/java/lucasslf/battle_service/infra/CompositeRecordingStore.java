package lucasslf.battle_service.infra;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Primary store (S3/filesystem) plus the legacy Mongo store as a
 * read fallback: new recordings are written only to the primary —
 * Mongo one-document-per-event is no longer written — while replay
 * of a pre-slice-6 battle still finds its recording in Mongo.
 * Retention lists and deletes across both, so legacy recordings
 * age out under the same policy instead of accumulating forever.
 */
public class CompositeRecordingStore implements RecordingStore {

    private final RecordingStore primary;
    private final RecordingStore legacy;

    public CompositeRecordingStore(
            RecordingStore primary, RecordingStore legacy) {
        this.primary = primary;
        this.legacy = legacy;
    }

    @Override
    public String name() {
        return primary.name() + "+" + legacy.name() + "-legacy";
    }

    RecordingStore primary() {
        return primary;
    }

    @Override
    public void write(UUID battleId, List<String> events) {
        primary.write(battleId, events);
    }

    @Override
    public void writeFile(UUID battleId, Path recordingFile) {
        primary.writeFile(battleId, recordingFile);
    }

    @Override
    public Stream<String> readLines(UUID battleId) {
        return primary.exists(battleId)
                ? primary.readLines(battleId)
                : legacy.readLines(battleId);
    }

    @Override
    public boolean exists(UUID battleId) {
        return primary.exists(battleId) || legacy.exists(battleId);
    }

    @Override
    public void delete(UUID battleId) {
        primary.delete(battleId);
        legacy.delete(battleId);
    }

    @Override
    public List<RecordingInfo> list() {
        Map<String, RecordingInfo> byBattle = new HashMap<>();
        for (RecordingInfo info : legacy.list()) {
            byBattle.put(info.battleId(), info);
        }
        for (RecordingInfo info : primary.list()) {
            // A battle in both stores (re-run after the switch) is
            // as fresh as its newest copy.
            byBattle.merge(info.battleId(), info, (a, b) ->
                    a.lastModified().isAfter(b.lastModified()) ? a : b);
        }
        return byBattle.values().stream()
                .sorted(Comparator.comparing(
                        RecordingInfo::lastModified))
                .toList();
    }

    @Override
    public void quarantine(UUID battleId, Path recordingFile) {
        primary.quarantine(battleId, recordingFile);
    }

    @Override
    public List<RecordingInfo> listQuarantine() {
        Map<String, RecordingInfo> byBattle = new HashMap<>();
        for (RecordingInfo info : legacy.listQuarantine()) {
            byBattle.put(info.battleId(), info);
        }
        for (RecordingInfo info : primary.listQuarantine()) {
            byBattle.merge(info.battleId(), info, (a, b) ->
                    a.lastModified().isAfter(b.lastModified()) ? a : b);
        }
        return byBattle.values().stream()
                .sorted(Comparator.comparing(
                        RecordingInfo::lastModified))
                .toList();
    }

    @Override
    public void deleteQuarantine(UUID battleId) {
        primary.deleteQuarantine(battleId);
        legacy.deleteQuarantine(battleId);
    }
}
