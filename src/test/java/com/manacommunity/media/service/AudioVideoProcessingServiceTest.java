package com.manacommunity.media.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.manacommunity.common.model.Community;
import com.manacommunity.common.user.model.AppUser;
import com.manacommunity.common.user.security.UserPrincipal;
import com.manacommunity.media.config.FfmpegProperties;
import com.manacommunity.media.config.S3Properties;
import com.manacommunity.media.domain.entity.MediaFile;
import com.manacommunity.media.domain.entity.MediaFile.*;
import com.manacommunity.media.domain.entity.MediaProcessingJob;
import com.manacommunity.media.domain.repository.MediaFileRepository;
import com.manacommunity.media.domain.repository.MediaProcessingJobRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@DisplayName("Audio/Video processing & fallback tests")
class AudioVideoProcessingServiceTest {

    @Autowired
    private AudioVideoProcessingService avService;

    @Autowired
    private MediaFileRepository fileRepository;

    @Autowired
    private MediaProcessingJobRepository jobRepository;

    @Autowired
    private S3StorageService s3StorageService;

    @Autowired
    private S3Properties s3Properties;

    @Test
    @DisplayName("isAudio recognizes audio MIME types and gracefully skips when FFmpeg disabled/absent")
    void gracefulFallbackWithoutFfmpeg() {
        assertThat(avService.isAudio("audio/mpeg")).isTrue();
        assertThat(avService.isAudio("audio/mp4")).isTrue();
        assertThat(avService.isAudio("video/mp4")).isFalse();

        assertThat(avService.isFfmpegAvailable()).isFalse();
        assertThat(avService.probeMetadata(Path.of("missing.mp4"))).isEmpty();
        assertThat(avService.transcodeVideoMp4(Path.of("missing.mp4"), Path.of("out.mp4"))).isFalse();
        assertThat(avService.packageHls(Path.of("missing.mp4"), Path.of("index.m3u8"))).isFalse();
    }

    @Test
    @DisplayName("MediaProcessingJobService records SKIPPED_NO_FFMPEG cleanly without crashing")
    void jobServiceHandlesMissingFfmpeg() {
        MediaFile file = fileRepository.save(MediaFile.builder()
                .communityId(1L)
                .ownerType(OwnerType.POST)
                .ownerId(55L)
                .uploadedBy(10L)
                .originalName("match-clip.mp4")
                .s3Key("public/post/55/video/sample.mp4")
                .mimeType("video/mp4")
                .sizeBytes(1024L)
                .mediaType(MediaType.VIDEO)
                .accessLevel(AccessLevel.PUBLIC)
                .processingStatus(ProcessingStatus.QUEUED)
                .build());

        MediaProcessingJobService svc = new MediaProcessingJobService(
                fileRepository,
                jobRepository,
                new AudioVideoProcessingService(new FfmpegProperties(false, "ffmpeg", "ffprobe", 10, 6), new ObjectMapper()),
                s3StorageService,
                s3Properties);

        svc.processAsync(file.getId(), new byte[]{1, 2, 3}, MediaProcessingJob.TargetFormat.MP4_H264);

        MediaFile updated = fileRepository.findById(file.getId()).orElseThrow();
        assertThat(updated.getProcessingStatus()).isEqualTo(ProcessingStatus.SKIPPED_NO_FFMPEG);

        AppUser user = AppUser.builder().id(10L).role("RESIDENT")
                .community(Community.builder().id(1L).build()).build();
        UserPrincipal caller = new UserPrincipal(10L, "u@test.mana", null,
                List.of(new SimpleGrantedAuthority("ROLE_RESIDENT")), user);
        assertThat(svc.listJobs(file.getId(), caller)).hasSize(1);
        assertThat(svc.listJobs(file.getId(), caller).get(0).status())
                .isEqualTo(MediaProcessingJob.JobStatus.SKIPPED_NO_FFMPEG);
    }
}
