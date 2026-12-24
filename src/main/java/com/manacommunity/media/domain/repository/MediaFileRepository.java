package com.manacommunity.media.domain.repository;

import com.manacommunity.media.domain.entity.MediaFile;
import com.manacommunity.media.domain.entity.MediaFile.*;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface MediaFileRepository extends JpaRepository<MediaFile, Long>, JpaSpecificationExecutor<MediaFile> {

    Optional<MediaFile> findByS3KeyAndUploadedByAndStatus(String s3Key, Long uploadedBy, FileStatus status);

    /** Locks the row, for changes that also move or delete the stored file. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM MediaFile f WHERE f.id = :id")
    Optional<MediaFile> findByIdForUpdate(@Param("id") Long id);

    @Modifying
    @Query("UPDATE MediaFile f SET f.status = :status, f.deletedAt = :deletedAt WHERE f.id = :id")
    int softDelete(@Param("id") Long id, @Param("status") FileStatus status,
                   @Param("deletedAt") Instant deletedAt);

    @Query("SELECT SUM(f.sizeBytes) FROM MediaFile f WHERE f.communityId = :communityId AND f.status = 'ACTIVE'")
    Long sumActiveSizeBytesByCommunity(@Param("communityId") Long communityId);

    List<MediaFile> findByStatusAndDeletedAtBefore(FileStatus status, Instant before);

    Page<MediaFile> findByCommunityIdAndModerationStatus(Long communityId, ModerationStatus moderationStatus, Pageable pageable);

    Page<MediaFile> findByModerationStatus(ModerationStatus moderationStatus, Pageable pageable);

    List<MediaFile> findByRetentionTierAndRetentionExpiresAtBefore(RetentionTier retentionTier, Instant expiresBefore);

    List<MediaFile> findByStatusAndCreatedAtBefore(FileStatus status, Instant cutoff);
}
