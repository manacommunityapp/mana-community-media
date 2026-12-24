package com.manacommunity.media.domain.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.Instant;

/**
 * Tracks an async video/audio transcoding or HLS packaging job.
 */
@Entity
@Table(name = "media_processing_jobs", indexes = {
        @Index(name = "idx_media_processing_file", columnList = "media_file_id, created_at"),
        @Index(name = "idx_media_processing_status", columnList = "status")
})
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MediaProcessingJob {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "media_file_id", nullable = false)
    private Long mediaFileId;

    @Column(name = "community_id", nullable = false)
    private Long communityId;

    @Column(name = "target_format", nullable = false, length = 30)
    @Enumerated(EnumType.STRING)
    private TargetFormat targetFormat;

    @Column(name = "status", nullable = false, length = 30)
    @Enumerated(EnumType.STRING)
    @Builder.Default
    private JobStatus status = JobStatus.QUEUED;

    @Column(name = "output_s3_key", length = 1024)
    private String outputS3Key;

    @Column(name = "output_cdn_url", length = 1024)
    private String outputCdnUrl;

    @Column(name = "error_message", length = 500)
    private String errorMessage;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    public enum TargetFormat {
        MP4_H264,
        HLS,
        M4A_AAC,
        THUMBNAIL
    }

    public enum JobStatus {
        QUEUED,
        PROCESSING,
        COMPLETED,
        SKIPPED_NO_FFMPEG,
        FAILED
    }
}
