package lucasslf.battle_engine.recording;

import java.io.IOException;

/**
 * A recording writer: receives one JSON event object per line as the
 * battle runs. Streamable (events are written live, so a consumer
 * can follow a battle in progress) and storable (the same lines are
 * the stored recording). The Mongo writer for battle-service is a
 * later slice; this interface is what it will implement.
 */
public interface RecordingWriter extends AutoCloseable {

    /** Write one event (a JSON object, no trailing newline needed). */
    void writeEvent(String json) throws IOException;

    @Override
    void close() throws IOException;
}
