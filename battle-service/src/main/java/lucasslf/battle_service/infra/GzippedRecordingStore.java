package lucasslf.battle_service.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Base for object-style recording stores: one gzipped JSONL object
 * per battle under {@code recordings/<battleId>.jsonl.gz}, rejected
 * recordings under {@code quarantine/<battleId>.jsonl.gz}.
 * Subclasses only move whole objects by key (filesystem directory,
 * S3 bucket); gzip, key naming, and the best-effort write contract
 * live here.
 */
abstract class GzippedRecordingStore implements RecordingStore {

    private static final Logger log =
            LoggerFactory.getLogger(GzippedRecordingStore.class);

    /** Store the gzipped file under key, replacing any existing. */
    protected abstract void putObject(String key, Path gzippedFile)
            throws IOException;

    /** Open key for reading, or null when it does not exist. */
    protected abstract InputStream getObject(String key) throws IOException;

    protected abstract boolean objectExists(String key) throws IOException;

    protected abstract void deleteObject(String key) throws IOException;

    /** Keys under prefix with last-modified times. */
    protected abstract List<RecordingInfo> listObjects(String prefix)
            throws IOException;

    @Override
    public void write(UUID battleId, List<String> events) {
        Path gzipped = null;
        try {
            gzipped = Files.createTempFile("recording-", ".jsonl.gz");
            try (OutputStream out = new GZIPOutputStream(
                    Files.newOutputStream(gzipped))) {
                for (String event : events) {
                    out.write(event.getBytes(StandardCharsets.UTF_8));
                    out.write('\n');
                }
            }
            putObject(RecordingStore.recordingKey(battleId), gzipped);
        } catch (Exception e) {
            // Best-effort by design (see RecordingStore).
            log.error("Failed to store recording for battle "
                    + battleId + ": " + e);
        } finally {
            deleteQuietly(gzipped);
        }
    }

    @Override
    public void writeFile(UUID battleId, Path recordingFile) {
        gzipAndPut(RecordingStore.recordingKey(battleId), recordingFile,
                "store recording for battle " + battleId);
    }

    @Override
    public void quarantine(UUID battleId, Path recordingFile) {
        gzipAndPut(RecordingStore.quarantineKey(battleId), recordingFile,
                "quarantine recording for battle " + battleId);
    }

    private void gzipAndPut(String key, Path recordingFile, String what) {
        Path gzipped = null;
        try {
            gzipped = Files.createTempFile("recording-", ".jsonl.gz");
            try (InputStream in = RecordingStore.openNoFollow(recordingFile);
                 OutputStream out = new GZIPOutputStream(
                         Files.newOutputStream(gzipped))) {
                in.transferTo(out);
            }
            putObject(key, gzipped);
        } catch (Exception e) {
            log.error("Failed to " + what + ": " + e);
        } finally {
            deleteQuietly(gzipped);
        }
    }

    @Override
    public Stream<String> readLines(UUID battleId) {
        InputStream raw;
        try {
            raw = getObject(RecordingStore.recordingKey(battleId));
        } catch (IOException e) {
            throw RecordingStore.unchecked(
                    "failed to read recording " + battleId, e);
        }
        if (raw == null) {
            return Stream.empty();
        }
        try {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(
                            new GZIPInputStream(raw),
                            StandardCharsets.UTF_8));
            return reader.lines().onClose(() -> {
                try {
                    reader.close();
                } catch (IOException e) {
                    // Closing a read stream: nothing useful to do.
                }
            });
        } catch (IOException e) {
            try {
                raw.close();
            } catch (IOException ignored) {
                // Already failing with the gzip error below.
            }
            throw RecordingStore.unchecked(
                    "failed to gunzip recording " + battleId, e);
        }
    }

    @Override
    public boolean exists(UUID battleId) {
        try {
            return objectExists(RecordingStore.recordingKey(battleId));
        } catch (IOException e) {
            throw RecordingStore.unchecked(
                    "failed to check recording " + battleId, e);
        }
    }

    @Override
    public void delete(UUID battleId) {
        try {
            deleteObject(RecordingStore.recordingKey(battleId));
        } catch (IOException e) {
            throw RecordingStore.unchecked(
                    "failed to delete recording " + battleId, e);
        }
    }

    @Override
    public List<RecordingInfo> list() {
        try {
            List<RecordingInfo> recordings = listObjects("recordings/");
            recordings.sort(Comparator.comparing(
                    RecordingInfo::lastModified,
                    Comparator.nullsFirst(Comparator.naturalOrder())));
            return recordings;
        } catch (IOException e) {
            throw RecordingStore.unchecked("failed to list recordings", e);
        }
    }

    @Override
    public List<RecordingInfo> listQuarantine() {
        try {
            List<RecordingInfo> recordings = listObjects("quarantine/");
            recordings.sort(Comparator.comparing(
                    RecordingInfo::lastModified,
                    Comparator.nullsFirst(Comparator.naturalOrder())));
            return recordings;
        } catch (IOException e) {
            throw RecordingStore.unchecked(
                    "failed to list quarantined recordings", e);
        }
    }

    @Override
    public void deleteQuarantine(UUID battleId) {
        try {
            deleteObject(RecordingStore.quarantineKey(battleId));
        } catch (IOException e) {
            throw RecordingStore.unchecked(
                    "failed to delete quarantined recording "
                            + battleId, e);
        }
    }

    /** RecordingInfo for a listed key, or null for foreign keys. */
    static RecordingInfo infoFromKey(String key, Instant lastModified) {
        String battleId = RecordingStore.battleIdFromKey(key);
        if (battleId == null) {
            battleId = RecordingStore.battleIdFromKey(
                    key, "quarantine/");
        }
        return battleId == null ? null
                : new RecordingInfo(battleId,
                        lastModified == null ? Instant.EPOCH : lastModified);
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Temp file cleanup is best-effort.
        }
    }
}
