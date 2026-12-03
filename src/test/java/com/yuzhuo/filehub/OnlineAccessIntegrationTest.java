package com.yuzhuo.filehub;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuo.filehub.auth.AuthService;
import com.yuzhuo.filehub.auth.DownloadTicketService;
import com.yuzhuo.filehub.auth.TokenService;
import com.yuzhuo.filehub.dto.CreateShareRequest;
import com.yuzhuo.filehub.dto.LoginRequest;
import com.yuzhuo.filehub.dto.RegisterRequest;
import com.yuzhuo.filehub.service.FileStorageService;
import com.yuzhuo.filehub.service.ShareService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"file-hub.auth.single-session=true", "file-hub.share.require-auth=true",
        "file-hub.quota.default-bytes=524288000", "file-hub.rag.enabled=false"})
@ActiveProfiles("desktop")
@AutoConfigureMockMvc
class OnlineAccessIntegrationTest {
    private static final byte[] HOSTED_ZIP_BYTES = new byte[]{'P', 'K', 3, 4, 1, 2, 3, 4};
    private static final String HOSTED_SHA256SUMS =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef  FileHub-client-win64.zip\n";

    @TempDir static Path dir;
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        registry.add("filehub.data.dir", () -> dir.toAbsolutePath().toString().replace('\\', '/'));
        Path publicRoot = dir.resolve("public-web");
        Path downloads = publicRoot.resolve("downloads");
        Files.createDirectories(downloads);
        Files.write(downloads.resolve("FileHub-client-win64.zip"), HOSTED_ZIP_BYTES);
        Files.writeString(downloads.resolve("SHA256SUMS"), HOSTED_SHA256SUMS, StandardCharsets.UTF_8);
        String publicUri = publicRoot.toUri().toString();
        registry.add("spring.web.resources.static-locations", () -> "classpath:/static/," + publicUri);
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AuthService auth;
    @Autowired TokenService sessions;
    @Autowired FileStorageService files;
    @Autowired ShareService shares;

    @Test
    void protectedShareUsesTheReceivingSessionForDownloadAndPreview() throws Exception {
        var owner = auth.register(new RegisterRequest("file_owner", "password-owner"));
        var reader = auth.register(new RegisterRequest("file_reader", "password-reader"));
        assertEquals(524288000L, reader.user().storageQuotaBytes());
        var principal = sessions.authenticate(owner.token());
        var bytes = "online file".getBytes(StandardCharsets.UTF_8);
        var file = files.storeStream("online.txt", "", new ByteArrayInputStream(bytes), principal);
        var link = shares.create(new CreateShareRequest(file.fileId(), 1, false, null), principal);
        String path = "/api/public/share/" + link.token();
        mvc.perform(get("/api/file/config")).andExpect(jsonPath("$.data.shareRequireAuth").value(true));
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(post(path + "/verify").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        var verified = mvc.perform(post(path + "/verify").contentType(MediaType.APPLICATION_JSON).content("{}")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + reader.token()).secure(true))
                .andExpect(status().isOk()).andExpect(cookie().httpOnly(DownloadTicketService.SHARE_COOKIE, true))
                .andExpect(cookie().secure(DownloadTicketService.SHARE_COOKIE, true)).andReturn().getResponse();
        String url = json.readTree(verified.getContentAsString()).at("/data/downloadUrl").asText();
        Cookie binding = verified.getCookie(DownloadTicketService.SHARE_COOKIE);
        assertNotNull(binding);
        mvc.perform(get(url)).andExpect(status().isUnauthorized());
        mvc.perform(get(url).cookie(binding)).andExpect(status().isOk()).andExpect(content().bytes(bytes));
        mvc.perform(get(url + "&inline=true").cookie(binding).header(HttpHeaders.RANGE, "bytes=0-2"))
                .andExpect(status().isPartialContent()).andExpect(content().string("onl"));
        auth.login(new LoginRequest("file_reader", "password-reader"));
        mvc.perform(get(url).cookie(binding)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + reader.token()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void simultaneousLoginsLeaveOneSessionWithTheOriginalFile() throws Exception {
        var account = auth.register(new RegisterRequest("racing_user", "password-race"));
        var original = sessions.authenticate(account.token());
        var file = files.storeStream("keep.txt", "", new ByteArrayInputStream(new byte[]{42}), original);
        var gate = new CyclicBarrier(2);
        Callable<String> login = () -> {
            gate.await(10, TimeUnit.SECONDS);
            return auth.login(new LoginRequest("racing_user", "password-race")).token();
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(login);
            var b = pool.submit(login);
            var winners = Stream.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS))
                    .map(sessions::authenticate).filter(java.util.Objects::nonNull).toList();
            assertEquals(1, winners.size());
            assertNull(sessions.authenticate(account.token()));
            assertEquals("keep.txt", files.requireInfo(file.fileId(), winners.get(0)).getFileName());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void unknownStaticPathReturns404InsteadOf500() throws Exception {
        mvc.perform(get("/.well-known/security.txt"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40400));
    }

    @Test
    void downloadPageCspAndHostedClientPackagesWorkWithoutAuth() throws Exception {
        mvc.perform(get("/download.html"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy",
                        containsString("connect-src 'self' https://api.github.com")));

        mvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy", not(containsString("api.github.com"))));

        mvc.perform(get("/api/file/config"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy", not(containsString("api.github.com"))));

        mvc.perform(head("/downloads/FileHub-client-win64.zip"))
                .andExpect(status().isOk());

        mvc.perform(get("/downloads/FileHub-client-win64.zip"))
                .andExpect(status().isOk())
                .andExpect(content().bytes(HOSTED_ZIP_BYTES));

        mvc.perform(get("/downloads/SHA256SUMS"))
                .andExpect(status().isOk())
                .andExpect(content().string(HOSTED_SHA256SUMS));

        mvc.perform(head("/downloads/FileHub-client.msi"))
                .andExpect(status().isNotFound());
    }
}
