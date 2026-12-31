package com.manacommunity.media;

import com.intuit.karate.junit5.Karate;
import com.manacommunity.common.model.Community;
import com.manacommunity.common.security.JwtTokenProvider;
import com.manacommunity.common.user.model.AppUser;
import com.manacommunity.media.service.S3StorageService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MediaKarateTest {

    @LocalServerPort
    private int port;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @MockitoBean
    private S3StorageService s3StorageService;

    @Karate.Test
    Karate mediaApi() {
        AppUser resident = AppUser.builder()
                .id(11L).email("res@media.test").fullName("Media Resident").role("MEMBER")
                .community(Community.builder().id(1L).name("Media Society").build()).build();
        AppUser admin = AppUser.builder()
                .id(13L).email("adm@media.test").fullName("Media Admin").role("ADMIN")
                .community(Community.builder().id(1L).name("Media Society").build()).build();

        System.setProperty("karate.baseUrl", "http://localhost:" + port);
        System.setProperty("karate.residentToken", jwtTokenProvider.generateToken(resident));
        System.setProperty("karate.adminToken", jwtTokenProvider.generateToken(admin));
        return Karate.run("classpath:karate/media.feature");
    }
}
