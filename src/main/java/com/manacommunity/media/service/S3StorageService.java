package com.manacommunity.media.service;

import com.manacommunity.media.config.S3Properties;
import com.manacommunity.media.domain.entity.MediaFile;
import com.manacommunity.media.domain.entity.MediaFile.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.*;

import java.io.InputStream;
import java.net.URL;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.stream.Stream;

/**
 * Low-level wrapper around the AWS S3 SDK.
 * <p>
 * All higher-level media logic lives in {@link MediaService}; this class only speaks to S3.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class S3StorageService {

    private final S3Client       s3Client;
    private final S3Presigner    s3Presigner;
    private final S3Properties   props;
    private final CdnCache       cdnCache;

    // ─── Upload ──────────────────────────────────────────────────────────────

    /**
     * Directly uploads a byte array to S3 and returns the ETag.
     */
    public String uploadBytes(String bucket, String key, byte[] data,
                               String mimeType, Map<String, String> metadata,
                               String cannedAcl) {
        PutObjectRequest.Builder rb = PutObjectRequest.builder()
                .bucket(bucket)
                .key(key)
                .contentType(mimeType)
                .contentLength((long) data.length);

        if (metadata != null && !metadata.isEmpty()) rb.metadata(metadata);

        PutObjectResponse response = s3Client.putObject(rb.build(), RequestBody.fromBytes(data));
        log.debug("Uploaded s3://{}/{} ({} bytes), ETag={}", bucket, key, data.length, response.eTag());
        return response.eTag();
    }

    /**
     * Directly uploads a stream to S3 when size is known.
     */
    public String uploadStream(String bucket, String key, InputStream stream,
                                long contentLength, String mimeType) {
        PutObjectResponse response = s3Client.putObject(
                PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .contentType(mimeType)
                        .contentLength(contentLength)
                        .build(),
                RequestBody.fromInputStream(stream, contentLength)
        );
        return response.eTag();
    }

    // ─── Pre-signed URLs ─────────────────────────────────────────────────────

    /**
     * Generates a pre-signed GET URL for private assets with configurable TTL.
     */
    public URL generatePresignedGetUrl(String bucket, String key) {
        GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                .signatureDuration(props.presignedUrlTtl())
                .getObjectRequest(b -> b.bucket(bucket).key(key))
                .build();
        URL url = s3Presigner.presignGetObject(presignRequest).url();
        log.debug("Generated pre-signed GET URL for s3://{}/{}, TTL={}", bucket, key, props.presignedUrlTtl());
        return url;
    }

    /**
     * Generates a pre-signed PUT URL for direct-to-S3 browser uploads.
     */
    public PresignedPutUrl generatePresignedPutUrl(String bucket, String key,
                                                    String mimeType, long maxSizeBytes) {
        PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
                .signatureDuration(props.uploadPresignedTtl())
                .putObjectRequest(b -> b
                        .bucket(bucket)
                        .key(key)
                        .contentType(mimeType))
                .build();

        software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest presigned =
                s3Presigner.presignPutObject(presignRequest);

        Instant expiresAt = Instant.now().plus(props.uploadPresignedTtl());
        return new PresignedPutUrl(presigned.url().toString(), key, expiresAt);
    }

    // ─── Delete ──────────────────────────────────────────────────────────────

    public void deleteObject(String bucket, String key) {
        s3Client.deleteObject(DeleteObjectRequest.builder()
                .bucket(bucket)
                .key(key)
                .build());
        log.info("Deleted s3://{}/{}", bucket, key);
    }

    /** Deletes a file and its thumbnail from wherever they are stored, and from the CDN. */
    public void deleteFile(MediaFile file) {
        String bucket = bucketFor(file.getAccessLevel());
        List<String> keys = keysOf(file);
        keys.forEach(key -> deleteObject(bucket, key));
        if (file.getAccessLevel() == AccessLevel.PUBLIC) cdnCache.clear(keys);
    }

    // ─── Move ────────────────────────────────────────────────────────────────

    /**
     * Moves a file and its thumbnail between public and private storage under the same key.
     * Can be repeated after a failure. Returns false when the file itself is stored in neither.
     */
    public boolean moveFile(MediaFile file, AccessLevel from, AccessLevel to) {
        List<String> keys = keysOf(file);
        keys.forEach(key -> moveObject(key, bucketFor(from), bucketFor(to)));
        if (from == AccessLevel.PUBLIC) cdnCache.clear(keys);
        return objectSize(bucketFor(to), file.getS3Key()).isPresent();
    }

    private void moveObject(String key, String from, String to) {
        if (objectSize(from, key).isEmpty()) return; // already moved, or never stored
        s3Client.copyObject(r -> r.sourceBucket(from).sourceKey(key).destinationBucket(to).destinationKey(key));
        deleteObject(from, key);
        log.info("Moved {} from {} to {}", key, from, to);
    }

    private String bucketFor(AccessLevel level) {
        return level == AccessLevel.PUBLIC ? props.bucketPublic() : props.bucketPrivate();
    }

    private static List<String> keysOf(MediaFile file) {
        return Stream.of(file.getS3Key(), file.getThumbnailS3Key()).filter(Objects::nonNull).toList();
    }

    // ─── Existence Check ─────────────────────────────────────────────────────

    /** Size in bytes of a stored object, or empty when there is none. */
    public OptionalLong objectSize(String bucket, String key) {
        try {
            return OptionalLong.of(s3Client.headObject(
                    HeadObjectRequest.builder().bucket(bucket).key(key).build()).contentLength());
        } catch (NoSuchKeyException e) {
            return OptionalLong.empty();
        }
    }

    // ─── CDN URL ─────────────────────────────────────────────────────────────

    /**
     * Builds the permanent CDN URL for a public object key.
     */
    public String buildCdnUrl(String key) {
        return props.cdnBaseUrl().stripTrailing() + "/" + key.stripLeading();
    }

    // ─── DTO ─────────────────────────────────────────────────────────────────

    public record PresignedPutUrl(String uploadUrl, String s3Key, Instant expiresAt) {}
}
