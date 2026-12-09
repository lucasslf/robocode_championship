package lucasslf.battle_service.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Ed25519 signing for Kafka events (issue #83, advisory F3).
 * Kafka itself is unauthenticated, so producers sign the raw
 * payload bytes and consumers verify before acting; the
 * signature travels in Kafka headers, never in the payload.
 * Wire format is shared with the Python services'
 * infra/event_signing.py -- keep them in sync.
 *
 * Keys (F3): each producer holds ONLY its own Ed25519 private
 * key (EVENT_SIGNING_PRIVATE_KEY, base64url 32-byte seed, the
 * JWT key encoding) and signs with its own key id
 * (EVENT_SIGNING_KEY_ID). Every service receives the public-key
 * ring EVENT_VERIFY_PUBLIC_KEYS (key-id=base64url-public-key
 * pairs) and can verify but cannot forge another producer's
 * events -- unlike the old HMAC ring, where every holder of
 * EVENT_SIGNING_KEYS could sign as any service. Key ids are
 * {@code <service>} or {@code <service>/<version>}; a consumer
 * only accepts an event from the service authorised to produce
 * that event type. Generate keys with
 * scripts/event-signing-keys.py.
 *
 * Replay: signed bytes bind key id, Unix timestamp and a random
 * nonce (x-event-timestamp / x-event-nonce headers). Consumers
 * reject events older than EVENT_SIGNING_MAX_AGE_SECONDS
 * (default 48h) or more than 5 minutes in the future. The nonce
 * is not tracked; the timestamp window is the replay bound.
 *
 * Legacy transition: HMAC events (no x-event-signature-alg, or
 * hmac-sha256) are accepted -- and produced, when no private
 * key is configured -- ONLY when
 * EVENT_SIGNING_ALLOW_LEGACY_HMAC=true is explicitly set, for
 * one rollout while in-flight HMAC events drain. While it is
 * on, any holder of the old ring can still forge any producer.
 * Rotation: add {@code <service>/v2=<new public key>} to the
 * ring everywhere, flip that producer's private key and
 * EVENT_SIGNING_KEY_ID, then drop the old entry.
 */
final class EventSigning {

    private static final Logger log =
            LoggerFactory.getLogger(EventSigning.class);

    static final String KEY_ID_HEADER = "x-event-key-id";
    static final String SIGNATURE_HEADER = "x-event-signature";
    static final String ALG_HEADER = "x-event-signature-alg";
    static final String TIMESTAMP_HEADER = "x-event-timestamp";
    static final String NONCE_HEADER = "x-event-nonce";

    static final String ALG_ED25519 = "ed25519";
    static final String ALG_LEGACY_HMAC = "hmac-sha256";

    private static final long DEFAULT_MAX_AGE_SECONDS = 48L * 60 * 60;
    private static final long MAX_FUTURE_SKEW_SECONDS = 5L * 60;
    private static final byte[] DOMAIN =
            "robocode-event-v2\n".getBytes(StandardCharsets.UTF_8);
    // DER prefixes wrapping a raw 32-byte Ed25519 seed / public key.
    private static final byte[] PKCS8_PREFIX = HexFormat.of().parseHex(
            "302e020100300506032b657004220420");
    private static final byte[] X509_PREFIX = HexFormat.of().parseHex(
            "302a300506032b6570032100");
    private static final SecureRandom RANDOM = new SecureRandom();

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

    /** Signing/verify configuration; env in prod, explicit in tests. */
    static final class Config {
        String privateKeySeed;
        Map<String, String> publicKeys = Map.of();
        Map<String, String> legacyKeys = Map.of();
        boolean allowLegacy;
        long maxAgeSeconds = DEFAULT_MAX_AGE_SECONDS;

        static Config fromEnv() {
            Config config = new Config();
            config.privateKeySeed =
                    System.getenv("EVENT_SIGNING_PRIVATE_KEY");
            config.publicKeys = parsePublicKeys(
                    System.getenv("EVENT_VERIFY_PUBLIC_KEYS"));
            config.legacyKeys =
                    parseKeys(System.getenv("EVENT_SIGNING_KEYS"));
            config.allowLegacy = "true".equalsIgnoreCase(String.valueOf(
                    System.getenv("EVENT_SIGNING_ALLOW_LEGACY_HMAC"))
                    .trim());
            String maxAge =
                    System.getenv("EVENT_SIGNING_MAX_AGE_SECONDS");
            if (maxAge != null && !maxAge.isBlank()) {
                try {
                    long value = Long.parseLong(maxAge.trim());
                    if (value > 0) {
                        config.maxAgeSeconds = value;
                    }
                } catch (NumberFormatException e) {
                    log.warn("EVENT_SIGNING_MAX_AGE_SECONDS " + maxAge
                            + " is not an integer; using default "
                            + DEFAULT_MAX_AGE_SECONDS);
                }
            }
            return config;
        }
    }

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

    static Map<String, String> parsePublicKeys(String raw) {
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
            String value = eq < 0 ? "" : trimmed.substring(eq + 1).trim();
            byte[] decoded;
            try {
                decoded = Base64.getUrlDecoder().decode(value);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(
                        "EVENT_VERIFY_PUBLIC_KEYS entries must be "
                                + "key-id=base64url-public-key", e);
            }
            if (eq <= 0 || decoded.length != 32) {
                throw new IllegalStateException(
                        "EVENT_VERIFY_PUBLIC_KEYS entries must be "
                                + "key-id=base64url-public-key "
                                + "(32 raw bytes)");
            }
            keys.put(trimmed.substring(0, eq).trim(), value);
        }
        return keys;
    }

    private static byte[] b64UrlDecode(String value) {
        return Base64.getUrlDecoder().decode(value.trim());
    }

    private static String b64UrlEncode(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(data);
    }

    private static PrivateKey privateKey(String seedB64) {
        byte[] seed = b64UrlDecode(seedB64);
        if (seed.length != 32) {
            throw new IllegalStateException(
                    "EVENT_SIGNING_PRIVATE_KEY must be a base64url "
                            + "32-byte Ed25519 seed");
        }
        try {
            byte[] der = concat(PKCS8_PREFIX, seed);
            return KeyFactory.getInstance("Ed25519")
                    .generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (Exception e) {
            throw new IllegalStateException(
                    "invalid EVENT_SIGNING_PRIVATE_KEY", e);
        }
    }

    private static PublicKey publicKey(String rawB64) throws Exception {
        byte[] der = concat(X509_PREFIX, b64UrlDecode(rawB64));
        return KeyFactory.getInstance("Ed25519")
                .generatePublic(new X509EncodedKeySpec(der));
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static byte[] signedBytes(String keyId, long timestamp,
                                      String nonce, byte[] payload) {
        return concat(DOMAIN,
                (keyId + "\n" + timestamp + "\n" + nonce + "\n")
                        .getBytes(StandardCharsets.UTF_8),
                payload);
    }

    private static String legacySignature(String secret, byte[] payload) {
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
                Config.fromEnv());
    }

    static void sign(ProducerRecord<String, String> record,
                     String keyId, Config config) {
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        sign(record, keyId, config, Instant.now().getEpochSecond(),
                b64UrlEncode(nonce));
    }

    static void sign(ProducerRecord<String, String> record,
                     String keyId, Config config, long timestamp,
                     String nonce) {
        byte[] payload =
                record.value().getBytes(StandardCharsets.UTF_8);
        if (config.privateKeySeed != null
                && !config.privateKeySeed.isBlank()) {
            byte[] signature;
            try {
                Signature signer = Signature.getInstance("Ed25519");
                signer.initSign(privateKey(config.privateKeySeed));
                signer.update(signedBytes(keyId, timestamp, nonce,
                        payload));
                signature = signer.sign();
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("Ed25519 sign failed", e);
            }
            addHeader(record, KEY_ID_HEADER, keyId);
            addHeader(record, ALG_HEADER, ALG_ED25519);
            addHeader(record, TIMESTAMP_HEADER,
                    Long.toString(timestamp));
            addHeader(record, NONCE_HEADER, nonce);
            addHeader(record, SIGNATURE_HEADER, b64UrlEncode(signature));
            return;
        }
        if (config.allowLegacy) {
            String secret = keyId == null
                    ? null : config.legacyKeys.get(keyId);
            if (secret == null) {
                throw new IllegalStateException(
                        "EVENT_SIGNING_KEY_ID has no key in "
                                + "EVENT_SIGNING_KEYS; refusing to emit "
                                + "unsigned event");
            }
            log.warn("Signing " + keyId + " with legacy HMAC "
                    + "(transition flag on); configure "
                    + "EVENT_SIGNING_PRIVATE_KEY");
            addHeader(record, KEY_ID_HEADER, keyId);
            addHeader(record, ALG_HEADER, ALG_LEGACY_HMAC);
            addHeader(record, SIGNATURE_HEADER,
                    legacySignature(secret, payload));
            return;
        }
        throw new IllegalStateException(
                "EVENT_SIGNING_PRIVATE_KEY is not set (and legacy "
                        + "HMAC is not explicitly allowed); refusing "
                        + "to emit unsigned event");
    }

    private static void addHeader(ProducerRecord<String, String> record,
                                  String name, String value) {
        record.headers().add(name,
                value.getBytes(StandardCharsets.UTF_8));
    }

    static boolean verify(String eventType, String payload,
                          Headers headers) {
        return verify(eventType, payload, headers, Config.fromEnv(),
                Instant.now().getEpochSecond());
    }

    static boolean verify(String eventType, String payload,
                          Headers headers, Config config) {
        return verify(eventType, payload, headers, config,
                Instant.now().getEpochSecond());
    }

    static boolean verify(String eventType, String payload,
                          Headers headers, Config config, long now) {
        String expectedProducer = EVENT_PRODUCERS.get(eventType);
        String keyId = header(headers, KEY_ID_HEADER);
        String sig = header(headers, SIGNATURE_HEADER);
        String alg = header(headers, ALG_HEADER);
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
        if (sig == null || sig.isEmpty()) {
            log.warn("REJECTED " + eventType
                    + ": unsigned (key " + keyId + ")");
            return false;
        }
        byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);
        if (ALG_ED25519.equals(alg)) {
            return verifyEd25519(eventType, payloadBytes, headers,
                    keyId, sig, config, now);
        }
        if (alg == null || alg.isEmpty()
                || ALG_LEGACY_HMAC.equals(alg)) {
            if (!config.allowLegacy) {
                log.warn("REJECTED " + eventType
                        + ": legacy HMAC not allowed (key " + keyId
                        + "); producer must sign with Ed25519");
                return false;
            }
            return verifyLegacy(eventType, payloadBytes, keyId, sig,
                    config);
        }
        log.warn("REJECTED " + eventType
                + ": unknown signature alg " + alg);
        return false;
    }

    private static boolean verifyEd25519(String eventType, byte[] payload,
                                         Headers headers, String keyId,
                                         String sig, Config config,
                                         long now) {
        String publicKeyB64 = config.publicKeys.get(keyId);
        if (publicKeyB64 == null) {
            log.warn("REJECTED " + eventType
                    + ": unknown key " + keyId);
            return false;
        }
        String timestampRaw = header(headers, TIMESTAMP_HEADER);
        String nonce = header(headers, NONCE_HEADER);
        long timestamp;
        int nonceLength;
        try {
            timestamp = Long.parseLong(timestampRaw);
            nonceLength = b64UrlDecode(nonce).length;
        } catch (Exception e) {
            log.warn("REJECTED " + eventType
                    + ": missing/invalid timestamp or nonce");
            return false;
        }
        if (nonceLength < 8 || nonceLength > 64) {
            log.warn("REJECTED " + eventType + ": invalid nonce");
            return false;
        }
        if (timestamp < now - config.maxAgeSeconds) {
            log.warn("REJECTED " + eventType + ": stale event "
                    + "(timestamp " + timestamp + ", replay window "
                    + config.maxAgeSeconds + "s)");
            return false;
        }
        if (timestamp > now + MAX_FUTURE_SKEW_SECONDS) {
            log.warn("REJECTED " + eventType + ": timestamp "
                    + timestamp + " too far in the future");
            return false;
        }
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(publicKey(publicKeyB64));
            verifier.update(signedBytes(keyId, timestamp, nonce,
                    payload));
            if (!verifier.verify(b64UrlDecode(sig))) {
                log.warn("REJECTED " + eventType
                        + ": bad signature (key " + keyId + ")");
                return false;
            }
        } catch (Exception e) {
            log.warn("REJECTED " + eventType
                    + ": bad signature (key " + keyId + ")");
            return false;
        }
        return true;
    }

    private static boolean verifyLegacy(String eventType, byte[] payload,
                                        String keyId, String sig,
                                        Config config) {
        String secret = config.legacyKeys.get(keyId);
        if (secret == null) {
            log.warn("REJECTED " + eventType
                    + ": unknown legacy key " + keyId);
            return false;
        }
        String expected = legacySignature(secret, payload);
        if (!MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                sig.getBytes(StandardCharsets.UTF_8))) {
            log.warn("REJECTED " + eventType
                    + ": bad legacy signature (key " + keyId + ")");
            return false;
        }
        log.warn("Accepted " + eventType + " via legacy HMAC "
                + "(transition flag on, key " + keyId + ")");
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
