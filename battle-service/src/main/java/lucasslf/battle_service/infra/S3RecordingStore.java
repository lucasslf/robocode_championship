package lucasslf.battle_service.infra;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Recordings in S3 as gzipped JSONL objects:
 * {@code recordings/<battleId>.jsonl.gz} (prod store, slice 6).
 * Credentials come from the AWS SDK default chain — on the EC2 host
 * that is the instance role via IMDS (containers need the metadata
 * hop limit raised to 2; see docs/aws-auto-deploy.md). The sandbox
 * never sees these credentials: only the supervisor process holds
 * the client, and its environment is scrubbed before spawning.
 */
public class S3RecordingStore extends GzippedRecordingStore {

    private final S3Client s3;
    private final String bucket;

    public S3RecordingStore(S3Client s3, String bucket) {
        this.s3 = s3;
        this.bucket = bucket;
    }

    /**
     * Client from env-style settings. {@code endpoint} is optional
     * (S3-compatible stores / local testing); when set, path-style
     * access is used.
     */
    public static S3RecordingStore fromSettings(
            String bucket, String region, String endpoint) {
        S3ClientBuilder builder = S3Client.builder()
                .region(Region.of(region));
        if (endpoint != null && !endpoint.isBlank()) {
            builder.endpointOverride(URI.create(endpoint.trim()))
                    .forcePathStyle(true);
        }
        return new S3RecordingStore(builder.build(), bucket);
    }

    @Override
    public String name() {
        return "s3";
    }

    String bucket() {
        return bucket;
    }

    @Override
    protected void putObject(String key, Path gzippedFile)
            throws IOException {
        try {
            s3.putObject(PutObjectRequest.builder()
                            .bucket(bucket)
                            .key(key)
                            .contentType("application/gzip")
                            .build(),
                    RequestBody.fromFile(gzippedFile));
        } catch (SdkException e) {
            throw new IOException("S3 put " + key + " failed", e);
        }
    }

    @Override
    protected InputStream getObject(String key) throws IOException {
        try {
            return s3.getObject(GetObjectRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .build());
        } catch (NoSuchKeyException e) {
            return null;
        } catch (SdkException e) {
            throw new IOException("S3 get " + key + " failed", e);
        }
    }

    @Override
    protected boolean objectExists(String key) throws IOException {
        try {
            s3.headObject(HeadObjectRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .build());
            return true;
        } catch (SdkException e) {
            // HeadObject has no typed NoSuchKey: a 404 surfaces as
            // S3Exception with status 404.
            if (e instanceof software.amazon.awssdk.services.s3
                    .model.S3Exception s3e && s3e.statusCode() == 404) {
                return false;
            }
            throw new IOException("S3 head " + key + " failed", e);
        }
    }

    @Override
    protected void deleteObject(String key) throws IOException {
        try {
            s3.deleteObject(DeleteObjectRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .build());
        } catch (SdkException e) {
            throw new IOException("S3 delete " + key + " failed", e);
        }
    }

    @Override
    protected List<RecordingInfo> listObjects(String prefix)
            throws IOException {
        List<RecordingInfo> recordings = new ArrayList<>();
        String continuationToken = null;
        try {
            do {
                ListObjectsV2Response response = s3.listObjectsV2(
                        ListObjectsV2Request.builder()
                                .bucket(bucket)
                                .prefix(prefix)
                                .continuationToken(continuationToken)
                                .build());
                for (S3Object object : response.contents()) {
                    RecordingInfo info = infoFromKey(
                            object.key(), object.lastModified());
                    if (info != null) {
                        recordings.add(info);
                    }
                }
                continuationToken = Boolean.TRUE.equals(
                        response.isTruncated())
                        ? response.nextContinuationToken() : null;
            } while (continuationToken != null);
        } catch (SdkException e) {
            throw new IOException(
                    "S3 list " + prefix + " failed", e);
        }
        return recordings;
    }
}
