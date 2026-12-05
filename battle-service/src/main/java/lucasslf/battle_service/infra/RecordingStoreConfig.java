package lucasslf.battle_service.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/**
 * Recording store selection (slice 6), by environment:
 *
 * <ul>
 *   <li>{@code RECORDING_STORE=mongo} (default, backward compatible)
 *       — legacy one-document-per-event Mongo store only.</li>
 *   <li>{@code RECORDING_STORE=fs} — gzipped JSONL under
 *       {@code RECORDING_FS_DIR} (default {@code /recordings});
 *       dev/smoke, runner and API share the volume.</li>
 *   <li>{@code RECORDING_STORE=s3} — gzipped JSONL in
 *       {@code RECORDING_S3_BUCKET} (region
 *       {@code RECORDING_S3_REGION}, else {@code AWS_REGION} /
 *       {@code AWS_DEFAULT_REGION}, else ca-central-1; optional
 *       {@code RECORDING_S3_ENDPOINT} for S3-compatible stores).</li>
 * </ul>
 *
 * <p>fs/s3 wrap Mongo as a legacy read fallback
 * ({@link CompositeRecordingStore}): new recordings never write
 * Mongo documents again, old ones stay replayable and age out
 * under retention.
 *
 * <p>Prod compose selects s3 with the bucket coming from the host
 * .env. Until the bucket + IAM are set up and
 * {@code RECORDING_S3_BUCKET} is filled in, s3-without-bucket logs
 * loudly and falls back to Mongo, so a deploy cannot break
 * recordings before the AWS side exists (setup:
 * docs/aws-auto-deploy.md).
 */
@Configuration
public class RecordingStoreConfig {

    private static final Logger log =
            LoggerFactory.getLogger(RecordingStoreConfig.class);

    @Bean
    public RecordingStore recordingStore(MongoTemplate mongoTemplate) {
        RecordingStore store = create(System.getenv(), mongoTemplate);
        log.info("RECORDING STORE: " + store.name());
        return store;
    }

    static RecordingStore create(
            Map<String, String> env, MongoTemplate mongoTemplate) {
        MongoRecordingStore mongo = new MongoRecordingStore(mongoTemplate);
        mongo.ensureIndexes();
        String selected = env.getOrDefault("RECORDING_STORE", "mongo")
                .trim().toLowerCase(Locale.ROOT);
        return switch (selected) {
            case "", "mongo" -> mongo;
            case "fs" -> new CompositeRecordingStore(
                    new FileSystemRecordingStore(Path.of(
                            env.getOrDefault(
                                    "RECORDING_FS_DIR", "/recordings"))),
                    mongo);
            case "s3" -> s3Store(env, mongo);
            default -> throw new IllegalStateException(
                    "Unknown RECORDING_STORE '" + selected
                            + "' (expected s3, fs, or mongo)");
        };
    }

    private static RecordingStore s3Store(
            Map<String, String> env, MongoRecordingStore mongo) {
        String bucket = env.getOrDefault("RECORDING_S3_BUCKET", "")
                .trim();
        if (bucket.isEmpty()) {
            log.warn("WARNING: RECORDING_STORE=s3 but "
                    + "RECORDING_S3_BUCKET is not set; falling back "
                    + "to the Mongo recording store. Create the "
                    + "bucket + IAM policy and set "
                    + "RECORDING_S3_BUCKET in .env to enable object "
                    + "storage (docs/aws-auto-deploy.md).");
            return mongo;
        }
        String region = firstNonBlank(
                env.get("RECORDING_S3_REGION"),
                env.get("AWS_REGION"),
                env.get("AWS_DEFAULT_REGION"),
                "ca-central-1");
        return new CompositeRecordingStore(
                S3RecordingStore.fromSettings(
                        bucket, region,
                        env.get("RECORDING_S3_ENDPOINT")),
                mongo);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }
}
