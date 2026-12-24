package com.manacommunity.media.service;

import com.manacommunity.common.exception.ResourceNotFoundException;
import com.manacommunity.common.security.TenantAccessGuard;
import com.manacommunity.common.user.security.UserPrincipal;
import com.manacommunity.media.config.S3Properties;
import com.manacommunity.media.domain.entity.MediaFile;
import com.manacommunity.media.domain.entity.MediaFile.*;
import com.manacommunity.media.domain.entity.MediaProcessingJob;
import com.manacommunity.media.domain.repository.MediaFileRepository;
import com.manacommunity.media.dto.*;
import com.manacommunity.media.exception.MediaException;
import com.manacommunity.media.security.MediaAccessGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Core media business logic.
 *
 * <p>Handles three upload paths:
 * <ol>
 *   <li>Direct server-side multipart upload (small files, avatars)</li>
 *   <li>Pre-signed URL generation for direct client → S3 upload (large files)</li>
 *   <li>Async post-upload registration (client confirms after S3 upload)</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MediaService {

    private static final Pattern EXTENSION = Pattern.compile("\\.[A-Za-z0-9]{1,10}$");

    private final S3StorageService         s3Service;
    private final ImageProcessingService   imageService;
    private final MediaFileRepository      repository;
    private final S3Properties             s3Props;
    private final Tika                     tika;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AudioVideoProcessingService avProcessingService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MediaProcessingJobService processingJobService;

    // ─── Multipart Upload (server-mediated) ───────────────────────────────────

    @Transactional
    public MediaFileResponse uploadFile(MultipartFile file, UploadRequest req, UserPrincipal caller) {
        Long communityId = TenantAccessGuard.ownCommunityId(caller);
        Long ownerId = MediaAccessGuard.resolveOwnerId(caller, req.ownerType(), req.ownerId());

        byte[] bytes = readBytes(file);
        String mimeType = detectMimeType(bytes, file.getOriginalFilename());
        validateMimeType(mimeType);
        validateSize(bytes.length);

        String bucket = bucketFor(req.accessLevel());
        String s3Key  = buildS3Key(req.ownerType(), ownerId, req.mediaType(),
                                    file.getOriginalFilename(), req.accessLevel());

        String etag = s3Service.uploadBytes(bucket, s3Key, bytes, mimeType, null, null);
        String cdnUrl = req.accessLevel() == AccessLevel.PUBLIC
                ? s3Service.buildCdnUrl(s3Key) : null;

        MediaFile.MediaFileBuilder builder = MediaFile.builder()
                .communityId(communityId)
                .ownerType(req.ownerType())
                .ownerId(ownerId)
                .uploadedBy(caller.getId())
                .originalName(file.getOriginalFilename())
                .s3Key(s3Key)
                .mimeType(mimeType)
                .sizeBytes((long) bytes.length)
                .mediaType(req.mediaType())
                .accessLevel(req.accessLevel())
                .cdnUrl(cdnUrl)
                .etag(etag)
                .status(FileStatus.ACTIVE);

        if (imageService.isImage(mimeType)) {
            int[] dims = imageService.getDimensions(bytes);
            builder.widthPx(dims[0]).heightPx(dims[1]);
            addThumbnail(bytes, s3Key, bucket, builder);
        } else if (imageService.isVideo(mimeType)
                || (avProcessingService != null && avProcessingService.isAudio(mimeType))) {
            builder.processingStatus(ProcessingStatus.QUEUED);
        }

        MediaFile saved = repository.save(builder.build());
        if (processingJobService != null && saved.getProcessingStatus() == ProcessingStatus.QUEUED) {
            MediaProcessingJob.TargetFormat fmt = imageService.isVideo(mimeType)
                    ? MediaProcessingJob.TargetFormat.MP4_H264
                    : MediaProcessingJob.TargetFormat.M4A_AAC;
            processingJobService.processAsync(saved.getId(), bytes, fmt);
        }
        log.info("Uploaded media file id={} s3Key={} communityId={}", saved.getId(), s3Key, communityId);
        return toResponse(saved);
    }

    // ─── Pre-signed URL Generation (client-side upload) ───────────────────────

    /** Records who asked for the URL: only they can confirm the upload, with the details given here. */
    @Transactional
    public PresignedUploadResponse requestPresignedUploadUrl(PresignedUploadRequest req, UserPrincipal caller) {
        Long communityId = TenantAccessGuard.ownCommunityId(caller);
        Long ownerId = MediaAccessGuard.resolveOwnerId(caller, req.ownerType(), req.ownerId());
        validateMimeType(req.mimeType());
        validateSize(req.fileSizeBytes());

        String bucket = bucketFor(req.accessLevel());
        String s3Key  = buildS3Key(req.ownerType(), ownerId, req.mediaType(),
                                    req.fileName(), req.accessLevel());

        S3StorageService.PresignedPutUrl presigned = s3Service.generatePresignedPutUrl(
                bucket, s3Key, req.mimeType(), req.fileSizeBytes());

        repository.save(MediaFile.builder()
                .communityId(communityId)
                .ownerType(req.ownerType())
                .ownerId(ownerId)
                .uploadedBy(caller.getId())
                .originalName(req.fileName())
                .s3Key(s3Key)
                .mimeType(req.mimeType())
                .sizeBytes(req.fileSizeBytes())
                .mediaType(req.mediaType())
                .accessLevel(req.accessLevel())
                .status(FileStatus.PENDING_UPLOAD)
                .build());

        return new PresignedUploadResponse(
                presigned.uploadUrl(),
                presigned.s3Key(),
                presigned.expiresAt(),
                bucket
        );
    }

    /**
     * Called after client completes S3 direct upload to make the file available.
     */
    @Transactional
    public MediaFileResponse confirmUpload(ConfirmUploadRequest req, UserPrincipal caller) {
        MediaFile file = repository
                .findByS3KeyAndUploadedByAndStatus(req.s3Key(), caller.getId(), FileStatus.PENDING_UPLOAD)
                .orElseThrow(() -> new ResourceNotFoundException("No upload is waiting to be confirmed for this key"));

        String bucket = bucketFor(file.getAccessLevel());
        long size = s3Service.objectSize(bucket, file.getS3Key())
                .orElseThrow(() -> new MediaException("The file has not been uploaded yet"));
        if (size > s3Props.maxFileSizeBytes()) {
            s3Service.deleteObject(bucket, file.getS3Key());
        }
        validateSize(size);

        file.setSizeBytes(size);
        file.setCdnUrl(file.getAccessLevel() == AccessLevel.PUBLIC ? s3Service.buildCdnUrl(file.getS3Key()) : null);
        file.setStatus(FileStatus.ACTIVE);
        log.info("Confirmed direct S3 upload, media id={}", file.getId());
        return toResponse(repository.save(file));
    }

    // ─── Read / Access ────────────────────────────────────────────────────────

    public MediaFileResponse getFileById(Long id, UserPrincipal caller) {
        return toResponse(readable(id, caller));
    }

    /**
     * Returns a time-limited pre-signed GET URL for private files.
     * For public files, returns the permanent CDN URL.
     */
    public String getAccessUrl(Long id, UserPrincipal caller) {
        MediaFile file = readable(id, caller);
        if (file.getAccessLevel() == AccessLevel.PUBLIC) {
            return file.getCdnUrl();
        }
        return s3Service.generatePresignedGetUrl(s3Props.bucketPrivate(), file.getS3Key()).toString();
    }

    /** The files of the caller's community that the caller may see; null filters are ignored. */
    public Page<MediaFileResponse> list(UserPrincipal caller, OwnerType ownerType, Long ownerId,
                                        MediaType mediaType, Pageable pageable) {
        return repository.findAll(MediaAccessGuard.visibleTo(caller, ownerType, ownerId, mediaType), pageable)
                .map(this::toResponse);
    }

    // ─── Delete ──────────────────────────────────────────────────────────────

    /** The file is kept until the cleanup job runs, but its public link stops working now. */
    @Transactional
    public void softDelete(Long id, UserPrincipal caller) {
        MediaFile file = visible(repository.findByIdForUpdate(id), id, caller);
        MediaAccessGuard.assertCanDelete(caller, file);
        if (file.getStatus() == FileStatus.SOFT_DELETED) return; // a second delete must not restart the clock

        boolean wasPublic = file.unpublish();
        file.setStatus(FileStatus.SOFT_DELETED);
        file.setDeletedAt(Instant.now());
        repository.saveAndFlush(file);
        if (wasPublic) {
            s3Service.moveFile(file, AccessLevel.PUBLIC, AccessLevel.PRIVATE);
        }
        log.info("Soft-deleted media id={} s3Key={}", id, file.getS3Key());
    }

    /** Leaves nothing to restore or review, so this is for managers only. */
    @Transactional
    public void hardDelete(Long id, UserPrincipal caller) {
        MediaFile file = visible(repository.findByIdForUpdate(id), id, caller);
        TenantAccessGuard.assertManagerOf(caller, file.getCommunityId());

        s3Service.deleteFile(file);
        repository.softDelete(id, FileStatus.HARD_DELETED, Instant.now());
        log.info("Hard-deleted media id={} s3Key={}", id, file.getS3Key());
    }

    private MediaFile readable(Long id, UserPrincipal caller) {
        return visible(repository.findById(id), id, caller);
    }

    /** A file the caller may not see is reported as missing, so that ids reveal nothing. */
    private static MediaFile visible(Optional<MediaFile> found, Long id, UserPrincipal caller) {
        return found
                .filter(file -> MediaAccessGuard.canRead(caller, file))
                .orElseThrow(() -> new ResourceNotFoundException("Media file not found: " + id));
    }

    // ─── Storage Usage ────────────────────────────────────────────────────────

    public long getStorageUsageBytes(Long communityId) {
        Long total = repository.sumActiveSizeBytesByCommunity(communityId);
        return total != null ? total : 0L;
    }

    // ─── Internal Helpers ─────────────────────────────────────────────────────

    private void addThumbnail(byte[] bytes, String originalKey, String bucket,
                              MediaFile.MediaFileBuilder builder) {
        imageService.generateThumbnail(bytes).ifPresent(thumbBytes -> {
            String thumbKey = originalKey.replaceFirst("\\.[^./]*$", "") + "_thumb.jpg";
            s3Service.uploadBytes(bucket, thumbKey, thumbBytes, "image/jpeg", null, null);
            builder.thumbnailS3Key(thumbKey);
            if (bucket.equals(s3Props.bucketPublic())) {
                builder.thumbnailCdnUrl(s3Service.buildCdnUrl(thumbKey));
            }
        });
    }

    private String buildS3Key(OwnerType ownerType, Long ownerId, MediaType mediaType,
                               String originalName, AccessLevel level) {
        String prefix    = level == AccessLevel.PUBLIC ? "public" : "private";
        String folder    = ownerType.name().toLowerCase() + "/" + Optional.ofNullable(ownerId).map(Object::toString).orElse("shared");
        String typePath  = mediaType.name().toLowerCase();
        String uuid      = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String ext       = extractExtension(originalName);
        return String.format("%s/%s/%s/%s%s", prefix, folder, typePath, uuid, ext);
    }

    /** Only a plain extension: the name comes from the client and must not shape the storage path. */
    private String extractExtension(String filename) {
        Matcher ext = EXTENSION.matcher(filename == null ? "" : filename);
        return ext.find() ? ext.group().toLowerCase(Locale.ROOT) : "";
    }

    private String bucketFor(AccessLevel level) {
        return level == AccessLevel.PUBLIC ? s3Props.bucketPublic() : s3Props.bucketPrivate();
    }

    private String detectMimeType(byte[] bytes, String filename) {
        try {
            return tika.detect(bytes, filename);
        } catch (Exception e) {
            return "application/octet-stream";
        }
    }

    private void validateMimeType(String mimeType) {
        if (!s3Props.effectiveMimeTypes().contains(mimeType)) {
            throw new MediaException("Unsupported file type: " + mimeType);
        }
    }

    private void validateSize(long sizeBytes) {
        if (sizeBytes > s3Props.maxFileSizeBytes()) {
            throw new MediaException("File exceeds maximum allowed size of "
                    + s3Props.maxFileSizeBytes() / (1024 * 1024) + " MB");
        }
    }

    private byte[] readBytes(MultipartFile file) {
        try {
            return file.getBytes();
        } catch (IOException e) {
            throw new MediaException("Failed to read uploaded file: " + e.getMessage());
        }
    }

    private MediaFileResponse toResponse(MediaFile f) {
        return new MediaFileResponse(
                f.getId(), f.getCommunityId(), f.getOwnerType(), f.getOwnerId(),
                f.getOriginalName(), f.getS3Key(), f.getMimeType(), f.getSizeBytes(),
                f.getMediaType(), f.getAccessLevel(), f.getCdnUrl(),
                f.getWidthPx(), f.getHeightPx(), f.getThumbnailCdnUrl(),
                f.getStatus(), f.getModerationStatus(), f.getRetentionTier(),
                f.getDurationSeconds(), f.getVideoCodec(), f.getAudioCodec(),
                f.getBitrateKbps(), f.getTranscodedCdnUrl(), f.getHlsManifestCdnUrl(),
                f.getProcessingStatus(),
                f.getCreatedAt(), f.getUpdatedAt()
        );
    }
}
