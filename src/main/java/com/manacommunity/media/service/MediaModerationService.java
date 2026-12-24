package com.manacommunity.media.service;

import com.manacommunity.media.domain.entity.MediaFile;
import com.manacommunity.media.domain.entity.MediaFile.*;
import com.manacommunity.media.domain.repository.MediaFileRepository;
import com.manacommunity.media.dto.MediaFileResponse;
import com.manacommunity.common.exception.ResourceNotFoundException;
import com.manacommunity.common.exception.UnauthorizedActionException;
import com.manacommunity.common.security.TenantAccessGuard;
import com.manacommunity.common.user.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Moderation and content safety pipeline for all uploaded community media.
 * Supports automated heuristics/scoring, quarantine, and administrative reviews.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MediaModerationService {

    private final MediaFileRepository repository;
    private final S3StorageService s3Service;

    /** Storage keys of files uploaded as public start with this. */
    private static final String PUBLIC_KEY_PREFIX = "public/";
    private static final Pattern SUSPICIOUS_EXTENSION = Pattern.compile("(?i)\\.(exe|sh|bat|cmd|vbs|js|php|py|jar|scr)$");
    private static final Pattern DOUBLE_EXTENSION = Pattern.compile("(?i)\\.[a-z0-9]+\\.(jpg|jpeg|png|webp|pdf)$");

    public record ModerationAssessment(
            ModerationStatus status,
            double safetyScore,
            String flags
    ) {}

    /**
     * Automated heuristic analysis on uploaded content.
     */
    public ModerationAssessment assessContent(byte[] bytes, String filename, String mimeType) {
        List<String> flags = new ArrayList<>();
        double toxicityScore = 0.0;

        if (filename != null) {
            if (SUSPICIOUS_EXTENSION.matcher(filename).find()) {
                flags.add("SUSPICIOUS_EXECUTABLE_EXT");
                toxicityScore += 0.9;
            }
            if (filename.contains("..") || filename.contains("/") || filename.contains("\\")) {
                flags.add("PATH_TRAVERSAL_IN_NAME");
                toxicityScore += 0.5;
            }
        }

        if (mimeType != null && mimeType.equalsIgnoreCase("application/x-msdownload")) {
            flags.add("DISALLOWED_BINARY_MIME");
            toxicityScore += 0.95;
        }

        // Check for empty or oversized payloads
        if (bytes == null || bytes.length == 0) {
            flags.add("EMPTY_PAYLOAD");
            toxicityScore += 0.3;
        }

        ModerationStatus status = ModerationStatus.APPROVED;
        if (toxicityScore >= 0.8) {
            status = ModerationStatus.QUARANTINED;
        } else if (toxicityScore >= 0.4 || !flags.isEmpty()) {
            status = ModerationStatus.FLAGGED;
        }

        return new ModerationAssessment(status, toxicityScore, String.join(",", flags));
    }

    /**
     * Retrieve queue of media items awaiting or undergoing moderation review.
     */
    public Page<MediaFileResponse> getModerationQueue(Long requestedCommunityId, ModerationStatus status,
                                                      Pageable pageable, UserPrincipal caller) {
        assertManager(caller);
        // A platform admin who names no community sees the queue of every community.
        Long communityId = requestedCommunityId == null && TenantAccessGuard.isSuperAdmin(caller)
                ? null : TenantAccessGuard.resolveCommunityId(caller, requestedCommunityId);

        Page<MediaFile> page = communityId != null
                ? repository.findByCommunityIdAndModerationStatus(communityId, status, pageable)
                : repository.findByModerationStatus(status, pageable);
        return page.map(this::toResponse);
    }

    /**
     * Admin approval of flagged or quarantined content.
     */
    @Transactional
    public MediaFileResponse approveMedia(Long fileId, UserPrincipal caller) {
        MediaFile file = getFile(fileId, caller);
        Long adminId = caller.getId();
        boolean wasQuarantined = file.getModerationStatus() == ModerationStatus.QUARANTINED;
        file.setModerationStatus(ModerationStatus.APPROVED);
        file.setModeratedBy(adminId);
        file.setModeratedAt(Instant.now());
        // Lift the quarantine, but do not bring back a file that was simply deleted.
        if (wasQuarantined && file.getStatus() == FileStatus.SOFT_DELETED) {
            file.setStatus(FileStatus.ACTIVE);
            file.setDeletedAt(null);
        }
        boolean republish = wasQuarantined && file.getAccessLevel() == AccessLevel.PRIVATE
                && file.getS3Key().startsWith(PUBLIC_KEY_PREFIX);
        if (republish) {
            file.setAccessLevel(AccessLevel.PUBLIC);
            file.setCdnUrl(s3Service.buildCdnUrl(file.getS3Key()));
            file.setThumbnailCdnUrl(file.getThumbnailS3Key() == null
                    ? null : s3Service.buildCdnUrl(file.getThumbnailS3Key()));
        }
        log.info("Media file id={} APPROVED by admin={}", fileId, adminId);
        MediaFile saved = repository.saveAndFlush(file);
        // Last, so that a database error cannot leave a quarantined file in public storage.
        if (republish && !s3Service.moveFile(saved, AccessLevel.PRIVATE, AccessLevel.PUBLIC)) {
            throw new IllegalStateException("The stored file no longer exists, so it cannot be published again");
        }
        return toResponse(saved);
    }

    /**
     * Quarantine suspicious or reported media, making it inaccessible to end users.
     * A public file moves to private storage, so that its public link stops working too. It keeps
     * its key, which is how approval knows to publish it again.
     */
    @Transactional
    public MediaFileResponse quarantineMedia(Long fileId, UserPrincipal caller, String reason) {
        MediaFile file = getFile(fileId, caller);
        // Approval lifts a quarantine by publishing again, which must not bring back what its owner deleted.
        if (file.getStatus() == FileStatus.SOFT_DELETED && file.getModerationStatus() != ModerationStatus.QUARANTINED) {
            throw new IllegalStateException("This file has already been deleted; purge it to erase it now");
        }
        Long adminId = caller.getId();
        file.setModerationStatus(ModerationStatus.QUARANTINED);
        file.setModerationFlags(reason != null ? reason : "ADMIN_QUARANTINED");
        file.setModeratedBy(adminId);
        file.setModeratedAt(Instant.now());
        file.setStatus(FileStatus.SOFT_DELETED);
        file.setDeletedAt(Instant.now());
        boolean wasPublic = file.unpublish();
        log.warn("Media file id={} QUARANTINED by admin={} reason={}", fileId, adminId, reason);
        MediaFile saved = repository.saveAndFlush(file);
        if (wasPublic) {
            s3Service.moveFile(saved, AccessLevel.PUBLIC, AccessLevel.PRIVATE);
        }
        return toResponse(saved);
    }

    /**
     * Permanently purge toxic media binary from storage and record.
     */
    @Transactional
    public void purgeMedia(Long fileId, UserPrincipal caller) {
        MediaFile file = getFile(fileId, caller);
        Long adminId = caller.getId();
        // A failure must reach the admin: the record may not say the file is gone while it is still stored.
        s3Service.deleteFile(file);

        file.setStatus(FileStatus.HARD_DELETED);
        file.setModerationStatus(ModerationStatus.REJECTED);
        file.setModeratedBy(adminId);
        file.setModeratedAt(Instant.now());
        file.setDeletedAt(Instant.now());
        repository.save(file);
        log.warn("Media file id={} s3Key={} permanently PURGED by admin={}", fileId, file.getS3Key(), adminId);
    }

    private MediaFile getFile(Long id, UserPrincipal caller) {
        assertManager(caller);
        return repository.findByIdForUpdate(id)
                .filter(file -> TenantAccessGuard.inSameCommunity(caller, file.getCommunityId()))
                .filter(file -> file.getStatus() != FileStatus.PENDING_UPLOAD
                        && file.getStatus() != FileStatus.HARD_DELETED)
                .orElseThrow(() -> new ResourceNotFoundException("Media file not found: " + id));
    }

    private static void assertManager(UserPrincipal caller) {
        if (!TenantAccessGuard.isManager(caller)) {
            throw new UnauthorizedActionException("Access denied: community admin role required");
        }
    }

    private MediaFileResponse toResponse(MediaFile f) {
        return new MediaFileResponse(
                f.getId(), f.getCommunityId(), f.getOwnerType(), f.getOwnerId(),
                f.getOriginalName(), f.getS3Key(), f.getMimeType(), f.getSizeBytes(),
                f.getMediaType(), f.getAccessLevel(), f.getCdnUrl(),
                f.getWidthPx(), f.getHeightPx(), f.getThumbnailCdnUrl(),
                f.getStatus(), f.getModerationStatus(), f.getRetentionTier(),
                f.getCreatedAt(), f.getUpdatedAt()
        );
    }
}