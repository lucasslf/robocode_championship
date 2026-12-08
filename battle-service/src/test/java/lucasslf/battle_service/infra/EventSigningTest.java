package lucasslf.battle_service.infra;

import org.junit.jupiter.api.Test;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F3: per-producer Ed25519 signing. A consumer holding only
 * public keys (or another service's private key) cannot forge
 * battle-service events; replays outside the window are
 * rejected; legacy HMAC needs the explicit transition flag.
 */
class EventSigningTest {

    // Throwaway test keypairs (same seeds as the Python tests).
    private static final Map<String, String> PRIVATE_KEYS = Map.of(
            "championship-service",
            "Y0KN1cE5ECLLP9UvB_NFgvFIMOf-jdgapWm7SAMDuD8",
            "battle-service",
            "qUee1F3KNaqKV478qV8V9ekJuPRh1uMrY527VfV8tmA",
            "robot-service",
            "1xyTLIdN55vuZv_gSqXY3vTkYHasY4TgA5Yf6N_1fMU");
    private static final Map<String, String> PUBLIC_KEYS = Map.of(
            "championship-service",
            "-UpNiIplEoMmBeml6OJ94m6IsNeas2GziwFPap0GcbQ",
            "battle-service",
            "iNhAJHirWmbV2dUQzSisxOCuOk_7coF0-tPBkgawX7s",
            "robot-service",
            "lVGbjddBjFjMyqGknJgVErCEM-Y6jyi9V9h-_q6IH8A");
    private static final Map<String, String> LEGACY_KEYS = Map.of(
            "battle-service", "battle-secret-000000000000000");
    private static final String PAYLOAD =
            "{\"event\":\"BattleFinished\",\"score\":\"9999\"}";
    private static final String NONCE = "AAECAwQFBgcICQoLDA0ODw";

    private static EventSigning.Config producerConfig(String keyId) {
        EventSigning.Config config = new EventSigning.Config();
        config.privateKeySeed = PRIVATE_KEYS.get(keyId);
        config.publicKeys = PUBLIC_KEYS;
        return config;
    }

    private static Headers signedHeaders(String keyId,
                                         EventSigning.Config config,
                                         long timestamp) {
        ProducerRecord<String, String> record =
                new ProducerRecord<>("topic", PAYLOAD);
        EventSigning.sign(record, keyId, config, timestamp, NONCE);
        Headers headers = new RecordHeaders();
        record.headers().forEach(headers::add);
        return headers;
    }

    @Test
    void signedBattleFinishedVerifies() {
        long now = Instant.now().getEpochSecond();
        Headers headers = signedHeaders("battle-service",
                producerConfig("battle-service"), now);
        assertTrue(EventSigning.verify("BattleFinished", PAYLOAD,
                headers, producerConfig("battle-service"), now));
    }

    @Test
    void forgeWithWrongPrivateKeyRejected() {
        // Compromised robot-service signing as battle-service
        // with its own key must not verify.
        long now = Instant.now().getEpochSecond();
        EventSigning.Config attacker = new EventSigning.Config();
        attacker.privateKeySeed = PRIVATE_KEYS.get("robot-service");
        Headers headers = signedHeaders("battle-service", attacker, now);
        assertFalse(EventSigning.verify("BattleFinished", PAYLOAD,
                headers, producerConfig("battle-service"), now));
    }

    @Test
    void wrongProducerRejected() {
        long now = Instant.now().getEpochSecond();
        Headers headers = signedHeaders("championship-service",
                producerConfig("championship-service"), now);
        assertFalse(EventSigning.verify("BattleFinished", PAYLOAD,
                headers, producerConfig("battle-service"), now));
    }

    @Test
    void tamperedPayloadRejected() {
        long now = Instant.now().getEpochSecond();
        Headers headers = signedHeaders("battle-service",
                producerConfig("battle-service"), now);
        assertFalse(EventSigning.verify("BattleFinished",
                PAYLOAD.replace("9999", "1"), headers,
                producerConfig("battle-service"), now));
    }

    @Test
    void replayOutsideWindowRejected() {
        long signedAt = Instant.now().getEpochSecond()
                - 49L * 60 * 60; // default max age is 48h
        Headers headers = signedHeaders("battle-service",
                producerConfig("battle-service"), signedAt);
        assertFalse(EventSigning.verify("BattleFinished", PAYLOAD,
                headers, producerConfig("battle-service"),
                Instant.now().getEpochSecond()));
        // Inside the window (redelivery) it still verifies.
        assertTrue(EventSigning.verify("BattleFinished", PAYLOAD,
                headers, producerConfig("battle-service"),
                signedAt + 60));
    }

    @Test
    void futureTimestampRejected() {
        long now = Instant.now().getEpochSecond();
        Headers headers = signedHeaders("battle-service",
                producerConfig("battle-service"), now + 3600);
        assertFalse(EventSigning.verify("BattleFinished", PAYLOAD,
                headers, producerConfig("battle-service"), now));
    }

    @Test
    void legacyHmacOnlyWithExplicitFlag() {
        long now = Instant.now().getEpochSecond();
        EventSigning.Config legacy = new EventSigning.Config();
        legacy.legacyKeys = LEGACY_KEYS;
        legacy.allowLegacy = true;
        Headers headers = signedHeaders("battle-service", legacy, now);

        EventSigning.Config strict = producerConfig("battle-service");
        assertFalse(EventSigning.verify("BattleFinished", PAYLOAD,
                headers, strict, now));
        legacy.publicKeys = PUBLIC_KEYS;
        assertTrue(EventSigning.verify("BattleFinished", PAYLOAD,
                headers, legacy, now));
    }

    @Test
    void signingWithoutKeyOrFlagFails() {
        ProducerRecord<String, String> record =
                new ProducerRecord<>("topic", PAYLOAD);
        assertThrows(IllegalStateException.class, () ->
                EventSigning.sign(record, "battle-service",
                        new EventSigning.Config()));
    }

    @Test
    void parsePublicKeysRejectsBadKey() {
        assertThrows(IllegalStateException.class, () ->
                EventSigning.parsePublicKeys(
                        "battle-service=not-a-32-byte-key"));
    }

    @Test
    void crossLanguageSignatureVector() {
        // Same fixed vector as the Python test_event_signing:
        // Ed25519 is deterministic, so Java and Python must
        // produce byte-identical signatures.
        Headers headers = signedHeaders("battle-service",
                producerConfig("battle-service"), 1700000000L);
        assertEquals(
                "l_h7ilLjqkxmztH9IntJmjSvkzLk2LxEm8TlgiPCEu1yb55x"
                        + "VDC9wXbV2j8lI8xJSpAS9SeXxYqWYTM4i5p2AQ",
                new String(headers.lastHeader(
                        EventSigning.SIGNATURE_HEADER).value(),
                        StandardCharsets.UTF_8));
    }

    @Test
    void headersCarryAlgTimestampNonce() {
        long now = Instant.now().getEpochSecond();
        Headers headers = signedHeaders("battle-service",
                producerConfig("battle-service"), now);
        assertEquals("ed25519", new String(
                headers.lastHeader(EventSigning.ALG_HEADER).value(),
                StandardCharsets.UTF_8));
        assertEquals(Long.toString(now), new String(
                headers.lastHeader(EventSigning.TIMESTAMP_HEADER)
                        .value(), StandardCharsets.UTF_8));
        assertEquals(NONCE, new String(
                headers.lastHeader(EventSigning.NONCE_HEADER).value(),
                StandardCharsets.UTF_8));
    }
}
