package com.manacommunity.media.dto;

import com.manacommunity.media.domain.entity.MediaProcessingJob;

import java.time.Instant;

/**
 * Response DTO describing an async video/audio transcoding job.
 */
public record MediaProcessingJobResponse(
        Long id,
        Long mediaFileId,
        MediaProcessingJob.TargetFormat targetFormat,
        MediaProcessingJob.JobStatus status,
        String outputCdnUrl,
        String errorMessage,
        Instant startedAt,
        Instant completedAt,
        Instant createdAt
) {
    public static MediaProcessingJobResponse from(MediaProcessingJob job) {
        return new MediaProcessingJobResponse(
                job.getId(),
                job.getMediaFileId(),
                job.getTargetFormat(),
                job.getStatus(),
                job.getOutputCdnUrl(),
                job.getErrorMessage(),
                job.getStartedAt(),
                job.getCompletedAt(),
                job.getCreatedAt()
        );
    }
}
