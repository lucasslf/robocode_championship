package lucasslf.battle_service.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * HMAC signing for Kafka events (issue #83). Kafka itself is
 * unauthenticated, so producers sign the raw payload bytes and
 * consumers verify before acting; the signature travels in Kafka
 * headers, never in the payload.
 *
 * Keys: EVENT_SIGNING_KEYS is a comma-separated key ring of
 * key-id=secret pairs. Each service signs with its own key id
 * (EVENT_SIGNING_KEY_ID) and verifies against the whole ring.
 * Key ids are {@code <service>} or {@code <service>/<version>};
 * a consumer only accepts an event from the service authorised
 * to produce that event type. Rotation: add
 * {@code <service>/v2=<new secret>} everywhere, flip that
 * producer's EVENT_SIGNING_KEY_ID, then drop the old entry.
 */
final class EventSigning {

    private static final Logger log =
            LoggerFactory.getLogger(EventSigning.class);

    static final String KEY_ID_HEADER = "x-event-key-id";
    static final String SIGNATURE_HEADER = "x-event-signature";

    private static final Map<String, String> EVENT_PRODUCERS = Map.of(
            "BattleCreated", "championship-service",
            "BattleFinished", "battle-service",
            "BattleFailed", "battle-service",
            "RobotCreated", "robot-service",
            "ChampionshipCreated", "championship-service",
            "ChampionshipStarted", "championship-service",
            "ChampionshipFinished", "championship-service",
            "ChampionshipDeleted", "championship-service",
            "ChampionshipValidated", "robot-service",
            "ChampionshipInvalidated", "robot-service");

    private EventSigning() {
    }

    static Map<String, String> parseKeys(String raw) {
        Map<String, String> keys = new LinkedHashMap<>();
        if (raw == null) {
            return keys;
        }
        for (String pair : raw.split(",")) {
            String trimmed = pair.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0 || trimmed.length() - eq - 1 < 16) {
                throw new IllegalStateException(
                        "EVENT_SIGNING_KEYS entries must be "
                                + "key-id=secret (secret >= 16 chars)");
            }
            keys.put(trimmed.substring(0, eq).trim(),
                    trimmed.substring(eq + 1).trim());
        }
        return keys;
    }

    private static Map<String, String> keysFromEnv() {
        return parseKeys(System.getenv("EVENT_SIGNING_KEYS"));
    }

    private static String signature(String secret, byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(
                    secret.getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC failed", e);
        }
    }

    /** Sign a record in place; fails loudly when unconfigured. */
    static void sign(ProducerRecord<String, String> record) {
        sign(record, System.getenv("EVENT_SIGNING_KEY_ID"),
                keysFromEnv());
    }

    static void sign(ProducerRecord<String, String> record,
                     String keyId, Map<String, String> keys) {
        String secret = keyId == null ? null : keys.get(keyId);
        if (secret == null) {
            throw new IllegalStateException(
                    "EVENT_SIGNING_KEY_ID has no key in "
                            + "EVENT_SIGNING_KEYS; refusing to emit "
                            + "unsigned event");
        }
        record.headers().add(KEY_ID_HEADER,
                keyId.getBytes(StandardCharsets.UTF_8));
        record.headers().add(SIGNATURE_HEADER, signature(secret,
                record.value().getBytes(StandardCharsets.UTF_8))
                .getBytes(StandardCharsets.UTF_8));
    }

    static boolean verify(String eventType, String payload,
                          Headers headers) {
        return verify(eventType, payload, headers, keysFromEnv());
    }

    static boolean verify(String eventType, String payload,
                          Headers headers,
                          Map<String, String> keys) {
        String expectedProducer = EVENT_PRODUCERS.get(eventType);
        String keyId = header(headers, KEY_ID_HEADER);
        String sig = header(headers, SIGNATURE_HEADER);
        if (expectedProducer == null) {
            log.warn("REJECTED event " + eventType
                    + ": unknown event type");
            return false;
        }
        if (keyId == null
                || !expectedProducer.equals(keyId.split("/")[0])) {
            log.warn("REJECTED " + eventType
                    + ": key id " + keyId
                    + " is not authorised producer "
                    + expectedProducer);
            return false;
        }
        String secret = keys.get(keyId);
        if (secret == null || sig == null) {
            log.warn("REJECTED " + eventType
                    + ": unsigned or unknown key " + keyId);
            return false;
        }
        String expected = signature(secret,
                payload.getBytes(StandardCharsets.UTF_8));
        if (!MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                sig.getBytes(StandardCharsets.UTF_8))) {
            log.warn("REJECTED " + eventType
                    + ": bad signature (key " + keyId + ")");
            return false;
        }
        return true;
    }

    private static String header(Headers headers, String name) {
        if (headers == null) {
            return null;
        }
        Header header = headers.lastHeader(name);
        return header == null ? null
                : new String(header.value(), StandardCharsets.UTF_8);
    }
}
