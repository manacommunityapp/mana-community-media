package com.manacommunity.media.security;

import com.manacommunity.common.model.Community;
import com.manacommunity.common.security.JwtTokenProvider;
import com.manacommunity.common.user.model.AppUser;
import com.manacommunity.media.domain.entity.MediaFile;
import com.manacommunity.media.domain.entity.MediaFile.AccessLevel;
import com.manacommunity.media.domain.entity.MediaFile.FileStatus;
import com.manacommunity.media.domain.entity.MediaFile.MediaType;
import com.manacommunity.media.domain.entity.MediaFile.ModerationStatus;
import com.manacommunity.media.domain.entity.MediaFile.OwnerType;
import com.manacommunity.media.domain.repository.MediaFileRepository;
import com.manacommunity.media.service.MediaCleanupService;
import com.manacommunity.media.service.S3StorageService;
import com.manacommunity.media.service.S3StorageService.PresignedPutUrl;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.OptionalLong;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Sends real JWTs through the real security chain; only S3 is faked. */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class MediaAccessTest {

    private static final String FILES = "/api/media/files";
    private static final String MODERATION = "/api/media/admin/moderation/";
    private static final long OWN = 7001, OTHER = 7002;

    @Autowired MockMvc mvc;
    @Autowired JwtTokenProvider tokens;
    @Autowired MediaFileRepository files;
    @Autowired MediaCleanupService cleanup;
    @Autowired EntityManager em;
    @MockitoBean S3StorageService s3;

    private final AppUser resident = user(11, "MEMBER", OWN);
    private final AppUser neighbour = user(12, "MEMBER", OWN);
    private final AppUser admin = user(13, "ADMIN", OWN);
    private final AppUser outsideAdmin = user(14, "ADMIN", OTHER);
    private final AppUser platformAdmin = user(15, "SUPER_ADMIN", null);

    @BeforeEach
    void fakeStorage() throws Exception {
        when(s3.buildCdnUrl(anyString())).thenAnswer(i -> "https://cdn.test/" + i.getArgument(0));
        when(s3.generatePresignedGetUrl(anyString(), anyString()))
                .thenAnswer(i -> URI.create("https://s3.test/" + i.getArgument(1)).toURL());
        when(s3.generatePresignedPutUrl(anyString(), anyString(), anyString(), anyLong()))
                .thenAnswer(i -> new PresignedPutUrl("https://s3.test/put", i.getArgument(1), Instant.now()));
        when(s3.objectSize(anyString(), anyString())).thenReturn(OptionalLong.empty());
        when(s3.moveFile(any(), any(), any())).thenReturn(true);
    }

    @Test
    void onlyAccessTokensAreAccepted() throws Exception {
        call(HttpMethod.GET, FILES, null, null, 401);
        call(HttpMethod.GET, MODERATION + "queue", null, null, 401);
        mvc.perform(request(HttpMethod.GET, FILES)
                .header("Authorization", "Bearer " + tokens.generateRefreshToken(resident))).andExpect(status().is(401));
        call(HttpMethod.GET, "/actuator/metrics", admin, null, 403);
        call(HttpMethod.GET, FILES, user(16, "MEMBER", null), null, 403);
        call(HttpMethod.GET, "/api/v1/media/files", resident, null, 200);
    }

    @Test
    void privateFilesAreForTheUploaderThePersonTheyAreAboutAndManagers() throws Exception {
        Long about = file(OWN, admin, OwnerType.USER, 11L, AccessLevel.PRIVATE).getId();
        Long uploaded = file(OWN, resident, OwnerType.HELPDESK, 5L, AccessLevel.PRIVATE).getId();
        for (Long id : new Long[]{about, uploaded}) {
            call(HttpMethod.GET, FILES + "/" + id + "/access", resident, null, 200)
                    .andExpect(jsonPath("$.url").value(org.hamcrest.Matchers.startsWith("https://s3.test/")));
            call(HttpMethod.GET, FILES + "/" + id + "/access", admin, null, 200);
            for (AppUser stranger : new AppUser[]{neighbour, outsideAdmin}) {
                call(HttpMethod.GET, FILES + "/" + id, stranger, null, 404);
                call(HttpMethod.GET, FILES + "/" + id + "/access", stranger, null, 404);
                call(HttpMethod.DELETE, FILES + "/" + id, stranger, null, 404);
            }
        }
        call(HttpMethod.GET, FILES + "/" + uploaded, platformAdmin, null, 200);
    }

    @Test
    void listsHoldOnlyWhatTheCallerMaySee() throws Exception {
        file(OWN, neighbour, OwnerType.USER, 12L, AccessLevel.PUBLIC);
        file(OWN, neighbour, OwnerType.USER, 12L, AccessLevel.PRIVATE);
        file(OTHER, outsideAdmin, OwnerType.USER, 12L, AccessLevel.PUBLIC);
        MediaFile blocked = file(OWN, neighbour, OwnerType.USER, 12L, AccessLevel.PUBLIC);
        blocked.setModerationStatus(ModerationStatus.QUARANTINED);
        MediaFile pending = file(OWN, neighbour, OwnerType.USER, 12L, AccessLevel.PUBLIC);
        pending.setStatus(FileStatus.PENDING_UPLOAD);
        files.flush();

        for (String query : new String[]{"", "/by-owner?ownerType=USER&ownerId=12", "/by-type?mediaType=DOCUMENT"}) {
            call(HttpMethod.GET, FILES + query, resident, null, 200).andExpect(jsonPath("$.totalElements").value(1));
            call(HttpMethod.GET, FILES + query, neighbour, null, 200).andExpect(jsonPath("$.totalElements").value(2));
            call(HttpMethod.GET, FILES + query, admin, null, 200).andExpect(jsonPath("$.totalElements").value(2));
        }
        call(HttpMethod.GET, FILES + "/" + pending.getId(), neighbour, null, 404);
        call(HttpMethod.GET, FILES + "/" + blocked.getId(), neighbour, null, 404);
    }

    @Test
    void onlyTheUploaderOrAManagerDeletes() throws Exception {
        MediaFile mine = file(OWN, resident, OwnerType.USER, 11L, AccessLevel.PUBLIC);
        MediaFile legacy = file(OWN, null, OwnerType.USER, 11L, AccessLevel.PUBLIC);
        call(HttpMethod.DELETE, FILES + "/" + mine.getId(), neighbour, null, 403);
        call(HttpMethod.DELETE, FILES + "/" + legacy.getId(), neighbour, null, 403);
        call(HttpMethod.DELETE, FILES + "/" + mine.getId() + "/hard", resident, null, 403);
        call(HttpMethod.DELETE, FILES + "/" + mine.getId() + "/hard", outsideAdmin, null, 404);
        verify(s3, never()).deleteFile(any());

        call(HttpMethod.DELETE, FILES + "/" + legacy.getId(), resident, null, 204);
        call(HttpMethod.DELETE, FILES + "/" + mine.getId(), resident, null, 204);
        em.clear();
        assertThat(reload(mine).getStatus()).isEqualTo(FileStatus.SOFT_DELETED);
        call(HttpMethod.GET, FILES + "/" + mine.getId(), resident, null, 404);
        call(HttpMethod.DELETE, FILES + "/" + mine.getId() + "/hard", admin, null, 204);
        verify(s3).deleteFile(argThat(f -> f.getId().equals(mine.getId())));
    }

    @Test
    void uploadsBelongToTheCaller() throws Exception {
        upload(resident, "USER", "12", 403);
        upload(resident, "COMMUNITY", null, 403);
        upload(admin, "COMMUNITY", String.valueOf(OTHER), 403);
        upload(admin, "USER", "12", 201).andExpect(jsonPath("$.ownerId").value(12));
        upload(resident, "USER", null, 201).andExpect(jsonPath("$.ownerId").value(11))
                .andExpect(jsonPath("$.communityId").value(OWN))
                // The name on the test file is "a./../x.pdf/evil": none of it may reach the storage path.
                .andExpect(jsonPath("$.s3Key").value(org.hamcrest.Matchers.matchesPattern(
                        "private/user/11/document/[0-9a-f]{12}")));
        assertThat(files.findAll()).filteredOn(f -> Long.valueOf(11).equals(f.getOwnerId()))
                .singleElement().extracting(MediaFile::getUploadedBy).isEqualTo(11L);
    }

    @Test
    void aDirectUploadIsConfirmedOnlyByWhoeverAskedForIt() throws Exception {
        String key = askForUrl(resident);
        // Even once the object exists, nobody else can claim it, nor any key that was never issued.
        when(s3.objectSize(eq("test-private-bucket"), anyString())).thenReturn(OptionalLong.of(2048));
        call(HttpMethod.POST, FILES + "/confirm", neighbour, "{\"s3Key\":\"" + key + "\"}", 404);
        call(HttpMethod.POST, FILES + "/confirm", outsideAdmin, "{\"s3Key\":\"" + key + "\"}", 404);
        call(HttpMethod.POST, FILES + "/confirm", neighbour,
                "{\"s3Key\":\"private/user/11/document/abc_thumb.jpg\"}", 404);

        // Details sent now are ignored: they were fixed when the URL was issued.
        call(HttpMethod.POST, FILES + "/confirm", resident,
                "{\"s3Key\":\"" + key + "\",\"ownerId\":12,\"accessLevel\":\"PUBLIC\",\"fileSizeBytes\":1}", 201)
                .andExpect(jsonPath("$.ownerId").value(11))
                .andExpect(jsonPath("$.accessLevel").value("PRIVATE"))
                .andExpect(jsonPath("$.sizeBytes").value(2048))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        call(HttpMethod.POST, FILES + "/confirm", resident, "{\"s3Key\":\"" + key + "\"}", 404);
    }

    @Test
    void anUploadThatIsMissingOrTooBigIsRefused() throws Exception {
        String key = askForUrl(resident);
        call(HttpMethod.POST, FILES + "/confirm", resident, "{\"s3Key\":\"" + key + "\"}", 400);

        when(s3.objectSize("test-private-bucket", key)).thenReturn(OptionalLong.of(10_485_761));
        call(HttpMethod.POST, FILES + "/confirm", resident, "{\"s3Key\":\"" + key + "\"}", 400);
        verify(s3).deleteObject("test-private-bucket", key);
    }

    @Test
    void abandonedUploadsAreCleanedUp() throws Exception {
        askForUrl(resident);
        em.flush();
        em.createQuery("update MediaFile f set f.createdAt = :old where f.ownerId = 11")
                .setParameter("old", Instant.now().minusSeconds(3 * 3600)).executeUpdate();
        em.clear();
        cleanup.cleanOrphanedPendingUploads();
        em.clear();
        assertThat(files.findAll()).filteredOn(f -> Long.valueOf(11).equals(f.getOwnerId()))
                .singleElement().extracting(MediaFile::getStatus).isEqualTo(FileStatus.SOFT_DELETED);
    }

    @Test
    void moderationNeedsAManagerOfTheFilesCommunity() throws Exception {
        MediaFile flagged = file(OWN, resident, OwnerType.USER, 11L, AccessLevel.PUBLIC);
        flagged.setModerationStatus(ModerationStatus.FLAGGED);
        MediaFile foreign = file(OTHER, outsideAdmin, OwnerType.USER, 14L, AccessLevel.PUBLIC);
        foreign.setModerationStatus(ModerationStatus.FLAGGED);
        files.flush();
        String path = MODERATION + flagged.getId();

        call(HttpMethod.GET, MODERATION + "queue", resident, null, 403);
        call(HttpMethod.GET, MODERATION + "queue?communityId=" + OTHER, admin, null, 403);
        call(HttpMethod.GET, MODERATION + "queue", admin, null, 200).andExpect(jsonPath("$.totalElements").value(1));
        call(HttpMethod.GET, MODERATION + "queue", platformAdmin, null, 200).andExpect(jsonPath("$.totalElements").value(2));
        call(HttpMethod.GET, MODERATION + "queue?communityId=" + OTHER, platformAdmin, null, 200)
                .andExpect(jsonPath("$.totalElements").value(1));

        call(HttpMethod.POST, path + "/approve", resident, null, 403);
        call(HttpMethod.POST, path + "/quarantine", resident, null, 403);
        call(HttpMethod.DELETE, path + "/purge", resident, null, 403);
        call(HttpMethod.POST, path + "/approve", outsideAdmin, null, 404);
        call(HttpMethod.POST, path + "/quarantine", outsideAdmin, null, 404);
        call(HttpMethod.DELETE, path + "/purge", outsideAdmin, null, 404);
        verify(s3, never()).deleteFile(any());

        call(HttpMethod.POST, path + "/quarantine", admin, "{\"reason\":\"SPAM\"}", 200);
        assertThat(flagged.getModeratedBy()).isEqualTo(13L);
        call(HttpMethod.GET, FILES + "/" + flagged.getId() + "/access", resident, null, 404);
        call(HttpMethod.POST, path + "/approve", admin, null, 200).andExpect(jsonPath("$.status").value("ACTIVE"));
        call(HttpMethod.GET, FILES + "/" + flagged.getId() + "/access", resident, null, 200);
    }

    @Test
    void approvingDoesNotBringBackADeletedFile() throws Exception {
        MediaFile deleted = file(OWN, resident, OwnerType.USER, 11L, AccessLevel.PUBLIC);
        deleted.setModerationStatus(ModerationStatus.FLAGGED);
        deleted.setStatus(FileStatus.SOFT_DELETED);
        deleted.setDeletedAt(Instant.now());
        files.flush();
        call(HttpMethod.POST, MODERATION + deleted.getId() + "/approve", admin, null, 200)
                .andExpect(jsonPath("$.status").value("SOFT_DELETED"));
    }

    @Test
    void aFailedPurgeIsReportedAndLeavesTheRecord() throws Exception {
        MediaFile toxic = file(OWN, resident, OwnerType.USER, 11L, AccessLevel.PUBLIC);
        doThrow(new RuntimeException("S3 is down")).when(s3).deleteFile(any());
        call(HttpMethod.DELETE, MODERATION + toxic.getId() + "/purge", admin, null, 500);
        assertThat(toxic.getStatus()).isEqualTo(FileStatus.ACTIVE);
    }

    private String askForUrl(AppUser caller) throws Exception {
        String body = call(HttpMethod.POST, FILES + "/presigned-url", caller,
                "{\"ownerType\":\"USER\",\"mediaType\":\"DOCUMENT\",\"accessLevel\":\"PRIVATE\","
                        + "\"fileName\":\"id.pdf\",\"mimeType\":\"application/pdf\",\"fileSizeBytes\":10}", 200)
                .andReturn().getResponse().getContentAsString();
        return com.jayway.jsonpath.JsonPath.read(body, "$.s3Key");
    }

    private ResultActions upload(AppUser caller, String ownerType, String ownerId, int expected) throws Exception {
        MockHttpServletRequestBuilder upload = multipart(FILES + "/upload")
                .file(new MockMultipartFile("file", "a./../x.pdf/evil", "application/pdf",
                        "%PDF-1.4\n%%EOF".getBytes(StandardCharsets.UTF_8)))
                .param("ownerType", ownerType).param("mediaType", "DOCUMENT").param("accessLevel", "PRIVATE")
                .header("Authorization", "Bearer " + tokens.generateToken(caller));
        if (ownerId != null) upload.param("ownerId", ownerId);
        return mvc.perform(upload).andExpect(status().is(expected));
    }

    private ResultActions call(HttpMethod method, String path, AppUser caller, String body, int expected) throws Exception {
        MockHttpServletRequestBuilder call = request(method, URI.create(path));
        if (caller != null) call.header("Authorization", "Bearer " + tokens.generateToken(caller));
        if (body != null) call.contentType("application/json").content(body);
        return mvc.perform(call).andExpect(status().is(expected));
    }

    private MediaFile file(long community, AppUser uploader, OwnerType type, Long ownerId, AccessLevel level) {
        String key = level.name().toLowerCase() + "/" + UUID.randomUUID() + ".pdf";
        return files.saveAndFlush(MediaFile.builder().communityId(community)
                .uploadedBy(uploader == null ? null : uploader.getId()).ownerType(type).ownerId(ownerId)
                .originalName("a.pdf").s3Key(key).mimeType("application/pdf").sizeBytes(10L)
                .mediaType(MediaType.DOCUMENT).accessLevel(level)
                .cdnUrl(level == AccessLevel.PUBLIC ? "https://cdn.test/" + key : null).build());
    }

    private MediaFile reload(MediaFile file) {
        return files.findById(file.getId()).orElseThrow();
    }

    private static AppUser user(long id, String role, Long community) {
        return AppUser.builder().id(id).email("u" + id + "@example.test").role(role)
                .community(community == null ? null : Community.builder().id(community).build()).build();
    }
}
