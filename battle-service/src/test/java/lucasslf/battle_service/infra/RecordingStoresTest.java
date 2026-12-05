package lucasslf.battle_service.infra;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.mongodb.core.MongoTemplate;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RecordingStoresTest {

    private static final List<String> EVENTS = List.of(
            "{\"type\":\"battle_started\",\"battleId\":\"b\"}",
            "{\"type\":\"turn\",\"round\":1,\"turn\":0}");

    private static byte[] gzip(List<String> lines) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(bytes)) {
            for (String line : lines) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
                out.write('\n');
            }
        }
        return bytes.toByteArray();
    }

    private static List<String> gunzip(byte[] bytes) throws Exception {
        try (GZIPInputStream in = new GZIPInputStream(
                new ByteArrayInputStream(bytes))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .lines().toList();
        }
    }

    @Test
    void filesystemRoundTripIsGzippedJsonl(@TempDir Path dir)
            throws Exception {
        FileSystemRecordingStore store = new FileSystemRecordingStore(dir);
        UUID battleId = UUID.randomUUID();
        assertFalse(store.exists(battleId));
        try (Stream<String> lines = store.readLines(battleId)) {
            assertEquals(List.of(), lines.toList());
        }

        store.write(battleId, EVENTS);

        Path file = dir.resolve("recordings/" + battleId + ".jsonl.gz");
        assertTrue(Files.isRegularFile(file));
        byte[] bytes = Files.readAllBytes(file);
        assertEquals(0x1f, bytes[0] & 0xff); // gzip magic
        assertEquals(0x8b, bytes[1] & 0xff);
        assertEquals(EVENTS, gunzip(bytes));
        assertTrue(store.exists(battleId));
        try (Stream<String> lines = store.readLines(battleId)) {
            assertEquals(EVENTS, lines.toList());
        }
        assertEquals(List.of(battleId.toString()),
                store.list().stream()
                        .map(RecordingStore.RecordingInfo::battleId)
                        .toList());

        store.delete(battleId);
        assertFalse(store.exists(battleId));
        assertTrue(store.list().isEmpty());
    }

    @Test
    void filesystemWriteFileAndQuarantine(@TempDir Path dir)
            throws Exception {
        FileSystemRecordingStore store = new FileSystemRecordingStore(dir);
        UUID battleId = UUID.randomUUID();
        Path recording = dir.resolve("recording.jsonl");
        Files.write(recording, EVENTS, StandardCharsets.UTF_8);

        store.writeFile(battleId, recording);
        try (Stream<String> lines = store.readLines(battleId)) {
            assertEquals(EVENTS, lines.toList());
        }

        UUID rejected = UUID.randomUUID();
        store.quarantine(rejected, recording);
        Path quarantined = dir.resolve(
                "quarantine/" + rejected + ".jsonl.gz");
        assertTrue(Files.isRegularFile(quarantined));
        assertEquals(EVENTS, gunzip(Files.readAllBytes(quarantined)));
        // Quarantine is not a replayable/listed recording.
        assertFalse(store.exists(rejected));
        assertEquals(1, store.list().size());
    }

    @Test
    void compositeFallsBackToLegacyForReadsOnly(@TempDir Path dir) {
        FileSystemRecordingStore primary =
                new FileSystemRecordingStore(dir);
        UUID legacyBattle = UUID.randomUUID();
        UUID newBattle = UUID.randomUUID();
        RecordingStore legacy = new RecordingStore() {
            @Override
            public String name() {
                return "mongo";
            }

            @Override
            public void write(UUID battleId, List<String> events) {
                throw new AssertionError("legacy must not be written");
            }

            @Override
            public Stream<String> readLines(UUID battleId) {
                return battleId.equals(legacyBattle)
                        ? EVENTS.stream() : Stream.empty();
            }

            @Override
            public boolean exists(UUID battleId) {
                return battleId.equals(legacyBattle);
            }

            @Override
            public void delete(UUID battleId) {
            }

            @Override
            public List<RecordingInfo> list() {
                return List.of(new RecordingInfo(
                        legacyBattle.toString(), Instant.EPOCH));
            }
        };
        CompositeRecordingStore store =
                new CompositeRecordingStore(primary, legacy);

        store.write(newBattle, EVENTS);
        assertTrue(primary.exists(newBattle));
        try (Stream<String> lines = store.readLines(legacyBattle)) {
            assertEquals(EVENTS, lines.toList());
        }
        assertTrue(store.exists(legacyBattle));
        assertEquals(2, store.list().size());
    }

    @Test
    void configSelectsStoreFromEnv(@TempDir Path dir) {
        MongoTemplate mongo = mock(MongoTemplate.class);
        assertEquals("mongo",
                RecordingStoreConfig.create(Map.of(), mongo).name());
        assertEquals("fs+mongo-legacy", RecordingStoreConfig.create(
                Map.of("RECORDING_STORE", "fs",
                        "RECORDING_FS_DIR", dir.toString()),
                mongo).name());
        // s3 without a bucket: loud fallback to mongo, so prod can
        // select s3 before the bucket/IAM exist.
        assertEquals("mongo", RecordingStoreConfig.create(
                Map.of("RECORDING_STORE", "s3"), mongo).name());
        assertThrows(IllegalStateException.class, () ->
                RecordingStoreConfig.create(
                        Map.of("RECORDING_STORE", "bogus"), mongo));
    }

    @Test
    void s3WriteReadListDeleteWithMockClient() throws Exception {
        S3Client s3 = mock(S3Client.class);
        S3RecordingStore store = new S3RecordingStore(s3, "bucket");
        UUID battleId = UUID.randomUUID();
        String key = "recordings/" + battleId + ".jsonl.gz";

        // Capture the uploaded bytes during putObject: the store
        // deletes its temp gzip file once the put returns.
        byte[][] uploadedHolder = new byte[1][];
        when(s3.putObject(any(PutObjectRequest.class),
                any(RequestBody.class)))
                .thenAnswer(invocation -> {
                    RequestBody body = invocation.getArgument(1);
                    uploadedHolder[0] = body.contentStreamProvider()
                            .newStream().readAllBytes();
                    return PutObjectResponse.builder().build();
                });
        store.write(battleId, EVENTS);
        var putCaptor = org.mockito.ArgumentCaptor
                .forClass(PutObjectRequest.class);
        verify(s3).putObject(putCaptor.capture(),
                any(RequestBody.class));
        assertEquals("bucket", putCaptor.getValue().bucket());
        assertEquals(key, putCaptor.getValue().key());
        byte[] uploaded = uploadedHolder[0];
        assertEquals(EVENTS, gunzip(uploaded));

        when(s3.getObject(any(GetObjectRequest.class))).thenReturn(
                new ResponseInputStream<>(
                        GetObjectResponse.builder().build(),
                        new ByteArrayInputStream(gzip(EVENTS))));
        try (Stream<String> lines = store.readLines(battleId)) {
            assertEquals(EVENTS, lines.toList());
        }

        when(s3.getObject(any(GetObjectRequest.class)))
                .thenThrow(NoSuchKeyException.builder().build());
        try (Stream<String> lines = store.readLines(UUID.randomUUID())) {
            assertEquals(List.of(), lines.toList());
        }

        when(s3.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().build());
        assertTrue(store.exists(battleId));

        when(s3.listObjectsV2(any(ListObjectsV2Request.class)))
                .thenReturn(ListObjectsV2Response.builder()
                        .isTruncated(false)
                        .contents(S3Object.builder()
                                .key(key)
                                .lastModified(Instant.EPOCH)
                                .build())
                        .build());
        assertEquals(List.of(battleId.toString()),
                store.list().stream()
                        .map(RecordingStore.RecordingInfo::battleId)
                        .toList());

        store.delete(battleId);
        verify(s3).deleteObject(
                any(software.amazon.awssdk.services.s3.model
                        .DeleteObjectRequest.class));
        assertArrayEquals(new byte[]{0x1f, (byte) 0x8b},
                new byte[]{uploaded[0], uploaded[1]});
    }
}
