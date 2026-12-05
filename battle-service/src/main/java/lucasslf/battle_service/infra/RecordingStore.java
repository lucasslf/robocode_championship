package lucasslf.battle_service.infra;

import java.io.BufferedReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Persists battle recordings (battle-runner slice 6).
 *
 * <p>New recordings go to object storage as gzipped JSONL under
 * {@code recordings/<battleId>.jsonl.gz} (S3 in prod, a shared
 * filesystem volume in dev/smoke); MongoDB one-document-per-event is
 * the legacy store, kept as a read fallback for recordings written
 * before this slice. Selection is by {@code RECORDING_STORE}
 * (see {@link RecordingStoreConfig}).
 *
 * <p>Writes and quarantine are best-effort and must never throw: a
 * recording failure must not lose the BattleFinished event, so a
 * store that cannot write logs the failure and moves on. Reads
 * stream lines (a 35-round recording is ~42 MB uncompressed) and
 * the caller must close the stream.
 */
public interface RecordingStore {

    Logger log = LoggerFactory.getLogger(RecordingStore.class);

    /** One stored recording: battle id and when it was written. */
    record RecordingInfo(String battleId, Instant lastModified) {
    }

    /** Short store name for startup logs ("s3", "fs", "mongo"). */
    default String name() {
        return getClass().getSimpleName();
    }

    /** Store the recording's events for one battle, in order. */
    void write(UUID battleId, List<String> events);

    /**
     * Store a recording already written to a JSONL file (the sandbox
     * path). Object/filesystem stores gzip-stream the file without
     * loading it into memory; the default reads the lines.
     */
    default void writeFile(UUID battleId, Path recordingFile) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(openNoFollow(recordingFile),
                        StandardCharsets.UTF_8))) {
            write(battleId, reader.lines().toList());
        } catch (IOException e) {
            log.error("Failed to read recording file for battle "
                    + battleId + ": " + e);
        }
    }

    /**
     * Stream a recording's event lines in order; empty stream when
     * no recording exists. Caller closes the stream.
     */
    Stream<String> readLines(UUID battleId);

    boolean exists(UUID battleId);

    /** Delete one battle's recording (retention). */
    void delete(UUID battleId);

    /** All recordings, oldest first (retention). */
    List<RecordingInfo> list();

    /**
     * Quarantine a recording the validator rejected, under
     * {@code quarantine/<battleId>.jsonl.gz} for anti-cheat review.
     * Best-effort: never blocks the battle-failure path.
     */
    default void quarantine(UUID battleId, Path recordingFile) {
    }

    /**
     * Opens a sandbox-written recording without following
     * symlinks (issue #156): the file lives in the
     * sandbox-writable temp dir, and storing/quarantining must
     * never copy a symlink target into object storage.
     */
    static InputStream openNoFollow(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(
                file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(file + " is not a regular file");
        }
        return Channels.newInputStream(FileChannel.open(file,
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
    }

    /** Quarantined recordings, oldest first (retention, #162). */
    default List<RecordingInfo> listQuarantine() {
        return List.of();
    }

    /** Delete one quarantined recording (retention, #162). */
    default void deleteQuarantine(UUID battleId) {
    }

    static String recordingKey(UUID battleId) {
        return "recordings/" + battleId + ".jsonl.gz";
    }

    static String quarantineKey(UUID battleId) {
        return "quarantine/" + battleId + ".jsonl.gz";
    }

    /** Battle id from a {@code recordings/<uuid>.jsonl.gz} key. */
    static String battleIdFromKey(String key) {
        return battleIdFromKey(key, "recordings/");
    }

    /** Battle id from a {@code <prefix><uuid>.jsonl.gz} key. */
    static String battleIdFromKey(String key, String prefix) {
        String suffix = ".jsonl.gz";
        if (!key.startsWith(prefix) || !key.endsWith(suffix)) {
            return null;
        }
        String id = key.substring(
                prefix.length(), key.length() - suffix.length());
        try {
            UUID.fromString(id);
            return id;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static UncheckedIOException unchecked(String what, IOException e) {
        return new UncheckedIOException(what + ": " + e.getMessage(), e);
    }
}
