package com.manacommunity.media.service;

import com.manacommunity.common.exception.ResourceNotFoundException;
import com.manacommunity.common.user.security.UserPrincipal;
import com.manacommunity.media.config.S3Properties;
import com.manacommunity.media.domain.entity.MediaFile;
import com.manacommunity.media.domain.entity.MediaFile.AccessLevel;
import com.manacommunity.media.domain.entity.MediaFile.ProcessingStatus;
import com.manacommunity.media.domain.entity.MediaProcessingJob;
import com.manacommunity.media.domain.entity.MediaProcessingJob.JobStatus;
import com.manacommunity.media.domain.entity.MediaProcessingJob.TargetFormat;
import com.manacommunity.media.domain.repository.MediaFileRepository;
import com.manacommunity.media.domain.repository.MediaProcessingJobRepository;
import com.manacommunity.media.dto.MediaMetadata;
import com.manacommunity.media.dto.MediaProcessingJobResponse;
import com.manacommunity.media.security.MediaAccessGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Coordinates async video and audio transcoding jobs and updates MediaFile metadata/outputs.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MediaProcessingJobService {

    private final MediaFileRepository fileRepository;
    private final MediaProcessingJobRepository jobRepository;
    private final AudioVideoProcessingService avService;
    private final S3StorageService s3Service;
    private final S3Properties s3Props;

    @Transactional
    public MediaProcessingJobResponse enqueue(Long mediaFileId, TargetFormat format, UserPrincipal caller) {
        MediaFile file = fileRepository.findById(mediaFileId)
                .filter(f -> MediaAccessGuard.canRead(caller, f))
                .orElseThrow(() -> new ResourceNotFoundException("Media file not found: " + mediaFileId));

        MediaProcessingJob job = jobRepository.save(MediaProcessingJob.builder()
                .mediaFileId(file.getId())
                .communityId(file.getCommunityId())
                .targetFormat(format)
                .status(JobStatus.QUEUED)
                .build());

        file.setProcessingStatus(ProcessingStatus.QUEUED);
        fileRepository.save(file);

        return MediaProcessingJobResponse.from(job);
    }

    @Transactional(readOnly = true)
    public List<MediaProcessingJobResponse> listJobs(Long mediaFileId, UserPrincipal caller) {
        fileRepository.findById(mediaFileId)
                .filter(f -> MediaAccessGuard.canRead(caller, f))
                .orElseThrow(() -> new ResourceNotFoundException("Media file not found: " + mediaFileId));

        return jobRepository.findByMediaFileIdOrderByCreatedAtDesc(mediaFileId)
                .stream()
                .map(MediaProcessingJobResponse::from)
                .toList();
    }

    @Async
    @Transactional
    public void processAsync(Long mediaFileId, byte[] rawBytes, TargetFormat targetFormat) {
        Optional<MediaFile> found = fileRepository.findById(mediaFileId);
        if (found.isEmpty()) return;

        MediaFile file = found.get();
        MediaProcessingJob job = jobRepository.save(MediaProcessingJob.builder()
                .mediaFileId(file.getId())
                .communityId(file.getCommunityId())
                .targetFormat(targetFormat)
                .status(JobStatus.PROCESSING)
                .startedAt(Instant.now())
                .build());

        file.setProcessingStatus(ProcessingStatus.PROCESSING);
        fileRepository.save(file);

        if (!avService.isFfmpegAvailable()) {
            String msg = "FFmpeg binary unavailable on worker; skipped transcoding gracefully";
            log.info("{} (mediaId={})", msg, mediaFileId);
            job.setStatus(JobStatus.SKIPPED_NO_FFMPEG);
            job.setErrorMessage(msg);
            job.setCompletedAt(Instant.now());
            jobRepository.save(job);

            file.setProcessingStatus(ProcessingStatus.SKIPPED_NO_FFMPEG);
            file.setProcessingError(msg);
            fileRepository.save(file);
            return;
        }

        Path tempDir = null;
        try {
            tempDir = Files.createTempDirectory("mana-media-");
            Path inputFile = tempDir.resolve("input" + extractExt(file.getOriginalName()));
            Files.write(inputFile, rawBytes);

            Optional<MediaMetadata> metaOpt = avService.probeMetadata(inputFile);
            metaOpt.ifPresent(meta -> {
                file.setDurationSeconds(meta.durationSeconds());
                file.setVideoCodec(meta.videoCodec());
                file.setAudioCodec(meta.audioCodec());
                file.setBitrateKbps(meta.bitrateKbps());
                if (file.getWidthPx() == null && meta.widthPx() != null) file.setWidthPx(meta.widthPx());
                if (file.getHeightPx() == null && meta.heightPx() != null) file.setHeightPx(meta.heightPx());
            });

            String bucket = file.getAccessLevel() == AccessLevel.PUBLIC
                    ? s3Props.bucketPublic() : s3Props.bucketPrivate();
            boolean isPublic = bucket.equals(s3Props.bucketPublic());
            String baseKey = file.getS3Key().replaceFirst("\\.[^./]*$", "");

            if (avService.isVideo(file.getMimeType())) {
                Path thumbFile = tempDir.resolve("thumb.jpg");
                if (avService.extractVideoThumbnail(inputFile, thumbFile)) {
                    String thumbKey = baseKey + "_thumb.jpg";
                    s3Service.uploadBytes(bucket, thumbKey, Files.readAllBytes(thumbFile), "image/jpeg", null, null);
                    file.setThumbnailS3Key(thumbKey);
                    if (isPublic) file.setThumbnailCdnUrl(s3Service.buildCdnUrl(thumbKey));
                }
            }

            if (targetFormat == TargetFormat.MP4_H264) {
                Path outMp4 = tempDir.resolve("transcoded.mp4");
                if (avService.transcodeVideoMp4(inputFile, outMp4)) {
                    String outKey = baseKey + "_h264.mp4";
                    s3Service.uploadBytes(bucket, outKey, Files.readAllBytes(outMp4), "video/mp4", null, null);
                    file.setTranscodedS3Key(outKey);
                    String cdn = isPublic ? s3Service.buildCdnUrl(outKey) : null;
                    file.setTranscodedCdnUrl(cdn);
                    job.setOutputS3Key(outKey);
                    job.setOutputCdnUrl(cdn);
                }
            } else if (targetFormat == TargetFormat.M4A_AAC) {
                Path outM4a = tempDir.resolve("transcoded.m4a");
                if (avService.transcodeAudioM4a(inputFile, outM4a)) {
                    String outKey = baseKey + "_aac.m4a";
                    s3Service.uploadBytes(bucket, outKey, Files.readAllBytes(outM4a), "audio/mp4", null, null);
                    file.setTranscodedS3Key(outKey);
                    String cdn = isPublic ? s3Service.buildCdnUrl(outKey) : null;
                    file.setTranscodedCdnUrl(cdn);
                    job.setOutputS3Key(outKey);
                    job.setOutputCdnUrl(cdn);
                }
            } else if (targetFormat == TargetFormat.HLS) {
                Path hlsDir = Files.createDirectory(tempDir.resolve("hls"));
                Path playlist = hlsDir.resolve("index.m3u8");
                if (avService.packageHls(inputFile, playlist)) {
                    String hlsBaseKey = baseKey + "_hls";
                    try (Stream<Path> files = Files.list(hlsDir)) {
                        for (Path seg : files.toList()) {
                            String segName = seg.getFileName().toString();
                            String ct = segName.endsWith(".m3u8") ? "application/vnd.apple.mpegurl" : "video/MP2T";
                            s3Service.uploadBytes(bucket, hlsBaseKey + "/" + segName, Files.readAllBytes(seg), ct, null, null);
                        }
                    }
                    String manifestKey = hlsBaseKey + "/index.m3u8";
                    String manifestCdn = isPublic ? s3Service.buildCdnUrl(manifestKey) : null;
                    file.setHlsManifestS3Key(manifestKey);
                    file.setHlsManifestCdnUrl(manifestCdn);
                    job.setOutputS3Key(manifestKey);
                    job.setOutputCdnUrl(manifestCdn);
                }
            }

            job.setStatus(JobStatus.COMPLETED);
            job.setCompletedAt(Instant.now());
            jobRepository.save(job);

            file.setProcessingStatus(ProcessingStatus.COMPLETED);
            file.setProcessingError(null);
            fileRepository.save(file);
        } catch (Exception e) {
            log.warn("Media processing failed for mediaId={}: {}", mediaFileId, e.getMessage());
            job.setStatus(JobStatus.FAILED);
            job.setErrorMessage(truncate(e.getMessage(), 500));
            job.setCompletedAt(Instant.now());
            jobRepository.save(job);

            file.setProcessingStatus(ProcessingStatus.FAILED);
            file.setProcessingError(truncate(e.getMessage(), 500));
            fileRepository.save(file);
        } finally {
            cleanupDir(tempDir);
        }
    }

    private static String extractExt(String name) {
        if (name == null) return ".bin";
        int idx = name.lastIndexOf('.');
        return idx >= 0 ? name.substring(idx) : ".bin";
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static void cleanupDir(Path dir) {
        if (dir == null) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
