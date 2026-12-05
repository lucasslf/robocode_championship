package lucasslf.battle_engine.recording;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Writes the recording as JSON Lines (one event per line) to a file
 * or any {@link Writer}. Used by the demo, the self-test and the
 * local tooling; battle-service will add a Mongo writer behind the
 * same interface.
 */
public final class JsonLinesRecordingWriter implements RecordingWriter {

    private final Writer out;

    public JsonLinesRecordingWriter(Path file) throws IOException {
        this(Files.newBufferedWriter(file, StandardCharsets.UTF_8));
    }

    public JsonLinesRecordingWriter(Writer out) {
        // Large buffer, no per-event flush: a battle records tens
        // of thousands of events and flushing each one was a
        // syscall per line. close() flushes; a crashed battle's
        // recording is invalid either way (no battle_ended).
        this.out = new BufferedWriter(out, 64 * 1024);
    }

    @Override
    public synchronized void writeEvent(String json) throws IOException {
        out.write(json);
        out.write('\n');
    }

    @Override
    public void close() throws IOException {
        out.close();
    }
}
