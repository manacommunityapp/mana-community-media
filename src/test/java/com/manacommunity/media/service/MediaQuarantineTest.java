package com.manacommunity.media.service;

import com.manacommunity.common.exception.ResourceNotFoundException;
import com.manacommunity.common.model.Community;
import com.manacommunity.common.user.model.AppUser;
import com.manacommunity.common.user.security.UserPrincipal;
import com.manacommunity.media.domain.entity.MediaFile;
import com.manacommunity.media.domain.entity.MediaFile.AccessLevel;
import com.manacommunity.media.domain.entity.MediaFile.FileStatus;
import com.manacommunity.media.domain.entity.MediaFile.MediaType;
import com.manacommunity.media.domain.entity.MediaFile.ModerationStatus;
import com.manacommunity.media.domain.entity.MediaFile.OwnerType;
import com.manacommunity.media.domain.repository.MediaFileRepository;
import com.manacommunity.media.dto.MediaFileResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.CreateInvalidationRequest;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/**
 * Runs the real storage code against S3 and CloudFront clients that remember what is stored where.
 * Not transactional: what a failed request leaves in the database is part of what is checked.
 */
@SpringBootTest(properties = "media.s3.cloudfront-distribution-id=DIST1")
class MediaQuarantineTest {

    private static final String PUBLIC = "test-public-bucket:", PRIVATE = "test-private-bucket:";
    private static final String KEY = "public/user/5/avatar/q1.jpg", THUMB = "public/user/5/avatar/q1_thumb.jpg";

    @Autowired MediaModerationService moderation;
    @Autowired MediaService media;
    @Autowired MediaCleanupService cleanup;
    @Autowired MediaFileRepository files;
    @MockitoBean S3Client s3;
    @MockitoBean CloudFrontClient cloudFront;

    private final Set<String> stored = new TreeSet<>();
    private final List<String> cleared = new ArrayList<>();
    private final UserPrincipal admin = caller(13, "ADMIN");
    private boolean copyFails, deleteFails, cdnFails;
    private Long id;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void fakeStorage() {
        when(s3.headObject(any(HeadObjectRequest.class))).thenAnswer(i -> {
            HeadObjectRequest r = i.getArgument(0);
            if (!stored.contains(r.bucket() + ":" + r.key())) throw NoSuchKeyException.builder().build();
            return HeadObjectResponse.builder().contentLength(10L).build();
        });
        doAnswer(i -> {
            CopyObjectRequest.Builder b = CopyObjectRequest.builder();
            ((Consumer<CopyObjectRequest.Builder>) i.getArgument(0)).accept(b);
            CopyObjectRequest r = b.build();
            if (copyFails) throw new RuntimeException("copy failed");
            assertThat(stored).contains(r.sourceBucket() + ":" + r.sourceKey());
            stored.add(r.destinationBucket() + ":" + r.destinationKey());
            return null;
        }).when(s3).copyObject(any(Consumer.class));
        doAnswer(i -> {
            DeleteObjectRequest r = i.getArgument(0);
            if (deleteFails) throw new RuntimeException("delete failed");
            stored.remove(r.bucket() + ":" + r.key());
            return null;
        }).when(s3).deleteObject(any(DeleteObjectRequest.class));
        doAnswer(i -> {
            CreateInvalidationRequest.Builder b = CreateInvalidationRequest.builder();
            ((Consumer<CreateInvalidationRequest.Builder>) i.getArgument(0)).accept(b);
            CreateInvalidationRequest r = b.build();
            assertThat(r.distributionId()).isEqualTo("DIST1");
            assertThat(r.invalidationBatch().paths().quantity()).isEqualTo(r.invalidationBatch().paths().items().size());
            // Clearing before the file has left public storage would let the CDN fetch it again.
            assertThat(stored).noneMatch(o -> o.startsWith(PUBLIC));
            if (cdnFails) throw new RuntimeException("cdn failed");
            cleared.addAll(r.invalidationBatch().paths().items());
            return null;
        }).when(cloudFront).createInvalidation(any(Consumer.class));

        stored.addAll(List.of(PUBLIC + KEY, PUBLIC + THUMB));
        id = save(KEY, THUMB, AccessLevel.PUBLIC);
    }

    @AfterEach
    void clean() {
        files.deleteAll();
    }

    @Test
    void quarantineTakesThePublicLinkAwayAndApprovalBringsItBack() {
        MediaFileResponse hidden = moderation.quarantineMedia(id, admin, "SPAM");
        assertThat(stored).containsExactlyInAnyOrder(PRIVATE + KEY, PRIVATE + THUMB);
        assertThat(cleared).containsExactlyInAnyOrder("/" + KEY, "/" + THUMB);
        assertThat(hidden.cdnUrl()).isNull();
        assertThat(hidden.thumbnailCdnUrl()).isNull();
        assertThat(media.getAccessUrl(id, admin)).as("the admin can still review it, by signed link")
                .contains("test-private-bucket").contains("X-Amz-Signature");
        assertThatThrownBy(() -> media.getAccessUrl(id, caller(5, "MEMBER")))
                .isInstanceOf(ResourceNotFoundException.class);

        MediaFileResponse shown = moderation.approveMedia(id, admin);
        assertThat(stored).containsExactlyInAnyOrder(PUBLIC + KEY, PUBLIC + THUMB);
        assertThat(shown.cdnUrl()).isEqualTo("https://cdn.test.mana.community/" + KEY);
        assertThat(shown.thumbnailCdnUrl()).isEqualTo("https://cdn.test.mana.community/" + THUMB);
        assertThat(shown.accessLevel()).isEqualTo(AccessLevel.PUBLIC);
        assertThat(shown.status()).isEqualTo(FileStatus.ACTIVE);
    }

    @Test
    void aPrivateFileStaysPrivateThroughout() {
        String key = "private/user/5/document/p1.pdf";
        stored.add(PRIVATE + key);
        Long secret = save(key, null, AccessLevel.PRIVATE);
        moderation.quarantineMedia(secret, admin, null);
        MediaFileResponse approved = moderation.approveMedia(secret, admin);
        assertThat(approved.accessLevel()).isEqualTo(AccessLevel.PRIVATE);
        assertThat(approved.cdnUrl()).isNull();
        assertThat(stored).contains(PRIVATE + key).doesNotContain(PUBLIC + key);
        assertThat(cleared).isEmpty();
    }

    @Test
    void aFailedMoveIsReportedAndCanBeRepeated() {
        copyFails = true;
        assertThatThrownBy(() -> moderation.quarantineMedia(id, admin, "SPAM")).hasMessage("copy failed");
        assertThat(stored).contains(PUBLIC + KEY);
        assertThat(reload().getModerationStatus()).isEqualTo(ModerationStatus.APPROVED);

        copyFails = false;
        deleteFails = true;
        assertThatThrownBy(() -> moderation.quarantineMedia(id, admin, "SPAM")).hasMessage("delete failed");
        assertThat(reload().getAccessLevel()).isEqualTo(AccessLevel.PUBLIC);

        deleteFails = false;
        moderation.quarantineMedia(id, admin, "SPAM");
        moderation.quarantineMedia(id, admin, "SPAM AGAIN");
        assertThat(stored).containsExactlyInAnyOrder(PRIVATE + KEY, PRIVATE + THUMB);
        assertThat(reload().getModerationStatus()).isEqualTo(ModerationStatus.QUARANTINED);
    }

    @Test
    void aCdnFailureDoesNotUndoTheQuarantine() {
        cdnFails = true;
        moderation.quarantineMedia(id, admin, "SPAM");
        assertThat(stored).noneMatch(o -> o.startsWith(PUBLIC));
        assertThat(reload().getModerationStatus()).isEqualTo(ModerationStatus.QUARANTINED);
    }

    @Test
    void approvalFailsWhenTheStoredFileIsGone() {
        moderation.quarantineMedia(id, admin, "SPAM");
        stored.clear();
        assertThatThrownBy(() -> moderation.approveMedia(id, admin)).isInstanceOf(IllegalStateException.class);
        assertThat(reload().getModerationStatus()).isEqualTo(ModerationStatus.QUARANTINED);
    }

    @Test
    void deletingForGoodFindsTheFileWhereverItIs() {
        moderation.quarantineMedia(id, admin, "SPAM");
        moderation.purgeMedia(id, admin);
        assertThat(stored).isEmpty();
        assertThat(reload().getStatus()).isEqualTo(FileStatus.HARD_DELETED);

        cleared.clear();
        String key = "public/user/5/avatar/q2.jpg";
        stored.add(PUBLIC + key);
        media.hardDelete(save(key, null, AccessLevel.PUBLIC), admin);
        assertThat(stored).isEmpty();
        assertThat(cleared).containsExactly("/" + key);
    }

    @Test
    void deletingAFileTakesItsPublicLinkAwayAtOnce() {
        UserPrincipal uploader = caller(5, "MEMBER");
        media.softDelete(id, uploader);
        assertThat(stored).containsExactlyInAnyOrder(PRIVATE + KEY, PRIVATE + THUMB);
        assertThat(cleared).containsExactlyInAnyOrder("/" + KEY, "/" + THUMB);
        assertThat(reload().getCdnUrl()).isNull();
        assertThat(reload().getThumbnailCdnUrl()).isNull();
        assertThatThrownBy(() -> media.getAccessUrl(id, uploader)).isInstanceOf(ResourceNotFoundException.class);

        Instant deletedAt = reload().getDeletedAt();
        media.softDelete(id, admin);
        assertThat(reload().getDeletedAt()).isEqualTo(deletedAt);

        // No moderation step may publish it again.
        assertThatThrownBy(() -> moderation.quarantineMedia(id, admin, "SPAM")).isInstanceOf(IllegalStateException.class);
        moderation.approveMedia(id, admin);
        assertThat(reload().getStatus()).isEqualTo(FileStatus.SOFT_DELETED);
        assertThat(stored).noneMatch(o -> o.startsWith(PUBLIC));
    }

    @Test
    void aDeleteThatCannotMoveTheFileIsReportedAndCanBeRepeated() {
        copyFails = true;
        assertThatThrownBy(() -> media.softDelete(id, admin)).hasMessage("copy failed");
        assertThat(reload().getStatus()).isEqualTo(FileStatus.ACTIVE);
        copyFails = false;
        media.softDelete(id, admin);
        assertThat(stored).noneMatch(o -> o.startsWith(PUBLIC));
    }

    @Test
    void theCleanupJobErasesDeletedFilesFromPrivateStorage() {
        media.softDelete(id, admin);
        MediaFile old = reload();
        old.setDeletedAt(Instant.now().minus(31, ChronoUnit.DAYS));
        files.save(old);
        cleanup.purgeSoftDeletedFiles();
        assertThat(stored).isEmpty();
        assertThat(reload().getStatus()).isEqualTo(FileStatus.HARD_DELETED);
    }

    private MediaFile reload() {
        return files.findById(id).orElseThrow();
    }

    private Long save(String key, String thumb, AccessLevel level) {
        boolean open = level == AccessLevel.PUBLIC;
        return files.save(MediaFile.builder().communityId(1L).uploadedBy(5L).ownerType(OwnerType.USER).ownerId(5L)
                .originalName("a").s3Key(key).thumbnailS3Key(thumb).mediaType(MediaType.AVATAR).accessLevel(level)
                .cdnUrl(open ? "https://cdn.test.mana.community/" + key : null)
                .thumbnailCdnUrl(open && thumb != null ? "https://cdn.test.mana.community/" + thumb : null)
                .build()).getId();
    }

    private static UserPrincipal caller(long userId, String role) {
        AppUser user = AppUser.builder().id(userId).role(role).community(Community.builder().id(1L).build()).build();
        return new UserPrincipal(userId, "u@example.test", null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)), user);
    }
}
