package lucasslf.battle_engine.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Length-prefixed framing for the Phase 2 per-turn protocol
 * (docs/phase2-design.md section 3.1): a 4-byte big-endian unsigned
 * length followed by that many bytes of UTF-8 JSON, one message per
 * frame, over the inherited socketpair (slice 2 wires the socket;
 * this class is transport-agnostic stream code).
 *
 * <p>Caps are enforced <em>before</em> allocating the payload
 * buffer: a length prefix over cap is a protocol violation, not a
 * reason to read on. Invalid UTF-8 is likewise a violation, never
 * silently replaced.
 */
public final class FrameCodec {

    /** Robot-to-engine (intent/hello/ready) frame cap: 128 KiB. */
    public static final int MAX_ROBOT_FRAME_BYTES = 128 * 1024;

    /** Engine-to-robot (turn/hello/...) frame cap: 256 KiB. */
    public static final int MAX_ENGINE_FRAME_BYTES = 256 * 1024;

    private FrameCodec() {
    }

    /**
     * Writes one frame. Encoding a payload over {@code maxBytes} is
     * a trusted-side bug ({@link IllegalArgumentException}), not a
     * robot fault.
     */
    public static void writeFrame(OutputStream out, byte[] payload,
                                  int maxBytes) throws IOException {
        Phase2Gate.requireEnabled();
        if (payload.length > maxBytes) {
            throw new IllegalArgumentException("frame of "
                    + payload.length + " bytes exceeds cap " + maxBytes);
        }
        out.write((payload.length >>> 24) & 0xff);
        out.write((payload.length >>> 16) & 0xff);
        out.write((payload.length >>> 8) & 0xff);
        out.write(payload.length & 0xff);
        out.write(payload);
        out.flush();
    }

    /**
     * Reads one frame, or returns {@code null} on a clean EOF at a
     * frame boundary (the peer closed between frames). A truncated
     * prefix or payload, or a length over {@code maxBytes}, is a
     * {@link ProtocolViolationException}; the payload buffer is
     * allocated only after the cap check.
     */
    public static byte[] readFrame(InputStream in, int maxBytes)
            throws IOException, ProtocolViolationException {
        Phase2Gate.requireEnabled();
        int first = in.read();
        if (first < 0) {
            return null;
        }
        long length = first;
        for (int i = 0; i < 3; i++) {
            int b = in.read();
            if (b < 0) {
                throw new ProtocolViolationException(
                        "truncated frame length prefix");
            }
            length = (length << 8) | b;
        }
        if (length > maxBytes) {
            throw new ProtocolViolationException("frame length "
                    + length + " exceeds cap " + maxBytes);
        }
        byte[] payload = new byte[(int) length];
        int read = 0;
        while (read < payload.length) {
            int n = in.read(payload, read, payload.length - read);
            if (n < 0) {
                throw new ProtocolViolationException(
                        "truncated frame payload: " + read + " of "
                                + payload.length + " bytes");
            }
            read += n;
        }
        return payload;
    }

    /** Strict UTF-8 decode: malformed input is a violation. */
    public static String decodeUtf8(byte[] payload)
            throws ProtocolViolationException {
        Phase2Gate.requireEnabled();
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(payload)).toString();
        } catch (CharacterCodingException e) {
            throw new ProtocolViolationException("invalid UTF-8 in frame");
        }
    }

    public static byte[] encodeUtf8(String text) {
        Phase2Gate.requireEnabled();
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
