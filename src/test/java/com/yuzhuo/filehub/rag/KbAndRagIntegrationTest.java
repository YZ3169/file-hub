package com.yuzhuo.filehub.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yuzhuo.filehub.auth.AuthException;
import com.yuzhuo.filehub.auth.AuthService;
import com.yuzhuo.filehub.auth.UserPrincipal;
import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.dto.AuthResponse;
import com.yuzhuo.filehub.dto.FileVO;
import com.yuzhuo.filehub.dto.LoginRequest;
import com.yuzhuo.filehub.dto.RegisterRequest;
import com.yuzhuo.filehub.entity.FileInfo;
import com.yuzhuo.filehub.entity.UserAccount;
import com.yuzhuo.filehub.mapper.FileInfoMapper;
import com.yuzhuo.filehub.mapper.UserAccountMapper;
import com.yuzhuo.filehub.rag.dto.UpsertMemberRequest;
import com.yuzhuo.filehub.rag.entity.KbEditGrant;
import com.yuzhuo.filehub.rag.entity.KbFileBinding;
import com.yuzhuo.filehub.rag.entity.KbSpace;
import com.yuzhuo.filehub.rag.entity.RagOutboxEvent;
import com.yuzhuo.filehub.rag.mapper.KbEditGrantMapper;
import com.yuzhuo.filehub.rag.mapper.KbFileBindingMapper;
import com.yuzhuo.filehub.rag.mapper.KbMemberMapper;
import com.yuzhuo.filehub.rag.mapper.KbSpaceMapper;
import com.yuzhuo.filehub.rag.mapper.RagOutboxEventMapper;
import com.yuzhuo.filehub.service.FileStorageService;
import com.yuzhuo.filehub.service.FolderService;
import com.yuzhuo.filehub.service.QuotaService;
import com.yuzhuo.filehub.storage.StorageBackend;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "server.port=0",
                "file-hub.cleanup-initial-delay-ms=3600000",
                "file-hub.rate-limit.enabled=false",
                "file-hub.rag.dispatch-interval-ms=3600000",
                "file-hub.rag.internal-secret=test-rag-secret"
        })
@ActiveProfiles("desktop")
@AutoConfigureMockMvc
class KbAndRagIntegrationTest {

    private static final Path DATA_DIR;
    private static final HttpServer RAG_STUB;
    private static final List<String> RECEIVED_EVENTS = new ArrayList<>();
    private static final AtomicReference<Boolean> STUB_ONLINE = new AtomicReference<>(true);

    static {
        try {
            DATA_DIR = Files.createTempDirectory("filehub-rag-test-");
            System.setProperty("filehub.data.dir", DATA_DIR.toString().replace('\\', '/'));

            RAG_STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            RAG_STUB.createContext("/health", ex -> {
                if (!STUB_ONLINE.get()) {
                    ex.sendResponseHeaders(503, -1);
                    ex.close();
                    return;
                }
                byte[] resp = ("{\"status\":\"ok\",\"qdrantMode\":\"local\",\"embeddingModel\":\"bge-m3\","
                        + "\"chatModel\":\"gpt-4o-mini\",\"embeddingConfigured\":true,\"chatConfigured\":true}")
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, resp.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(resp);
                }
            });
            RAG_STUB.createContext("/internal/events", ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                synchronized (RECEIVED_EVENTS) {
                    RECEIVED_EVENTS.add(body);
                }
                byte[] resp = "{\"accepted\":1}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, resp.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(resp);
                }
            });
            RAG_STUB.createContext("/internal/search", ex -> {
                byte[] resp = ("{\"hits\":[{\"index\":1,\"kbId\":\"kb-1\",\"fileId\":\"f-1\","
                        + "\"fileName\":\"guide.md\",\"relativePath\":\"docs/guide.md\",\"pageNo\":null,"
                        + "\"heading\":\"概述\",\"snippet\":\"命中片段\",\"score\":0.95,\"retrievalMode\":\"HYBRID\"}]}")
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, resp.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(resp);
                }
            });
            RAG_STUB.createContext("/internal/chat/config", ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if ("POST".equals(ex.getRequestMethod()) && (!ex.getRequestURI().getPath().endsWith("/test")
                        || !body.contains("embedding"))) {
                    ex.sendResponseHeaders(400, -1);
                    ex.close();
                    return;
                }
                if (!"test-rag-secret".equals(ex.getRequestHeaders().getFirst("X-Rag-Internal-Secret"))
                        || ("PUT".equals(ex.getRequestMethod()) && !body.contains("test-config-key"))) {
                    ex.sendResponseHeaders(401, -1);
                    ex.close();
                    return;
                }
                byte[] resp = ("{\"baseUrl\":\"https://example.org/v1\",\"model\":\"test-model\","
                        + "\"embedding\":{\"model\":\"demo\",\"apiKey\":\"nested-secret\"},"
                        + "\"hasApiKey\":true,\"overridden\":true,\"apiKey\":\"test-config-key\"}")
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(body.contains("invalid-model") ? 400 : 200, resp.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(resp);
                }
            });
            RAG_STUB.createContext("/internal/chat/stream", ex -> {
                ex.getRequestBody().readAllBytes();
                String sse = "event: citations\n"
                        + "data: [{\"index\":1,\"kbId\":\"kb-1\",\"fileId\":\"f-1\",\"fileName\":\"guide.md\",\"relativePath\":\"docs/guide.md\",\"pageNo\":null,\"heading\":\"概述\",\"snippet\":\"命中片段\",\"score\":0.95,\"retrievalMode\":\"HYBRID\"}]\n\n"
                        + "event: delta\n"
                        + "data: {\"content\":\"这是来自知识库的回答 [1]。\"}\n\n"
                        + "event: done\n"
                        + "data: {\"retrievalMode\":\"HYBRID\"}\n\n";
                byte[] resp = sse.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                ex.sendResponseHeaders(200, resp.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(resp);
                }
            });
            RAG_STUB.start();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void ragProps(DynamicPropertyRegistry registry) {
        registry.add("file-hub.rag.base-url",
                () -> "http://127.0.0.1:" + RAG_STUB.getAddress().getPort());
    }

    @AfterAll
    static void tearDown() throws IOException {
        RAG_STUB.stop(0);
        if (Files.exists(DATA_DIR)) {
            try (var walk = Files.walk(DATA_DIR)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
            }
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    AuthService authService;
    @Autowired
    FileStorageService fileStorageService;
    @Autowired
    FolderService folderService;
    @Autowired
    QuotaService quotaService;
    @Autowired
    FileInfoMapper fileInfoMapper;
    @Autowired
    KbFileBindingMapper bindingMapper;
    @Autowired
    RagOutboxEventMapper outboxMapper;
    @Autowired
    RagOutboxDispatcher dispatcher;
    @Autowired
    KbSpaceMapper spaceMapper;
    @Autowired
    KbMemberMapper memberMapper;
    @Autowired
    KbSpaceService spaceService;
    @Autowired
    KbEditGrantService editGrantService;
    @Autowired
    KbBindingService bindingService;
    @Autowired
    StorageBackend storageBackend;
    @Autowired
    JdbcTemplate jdbcTemplate;
    @Autowired
    ObjectMapper objectMapper;
    @Autowired
    RagProperties ragProperties;
    @Autowired
    KbEditGrantMapper grantMapper;
    @Autowired
    UserAccountMapper userAccountMapper;

    private AuthResponse registerOrLogin(String username) {
        try {
            return authService.register(new RegisterRequest(username, "pass123456"));
        } catch (RuntimeException e) {
            return authService.login(new LoginRequest(username, "pass123456"));
        }
    }

    @Test
    void onlySystemAdminsCanManageChatConfigAndSecretsAreNeverReturned() throws Exception {
        String path = "/api/admin/rag/chat-config";
        String body = "{\"baseUrl\":\"https://example.org/v1\",\"model\":\"test-model\",\"apiKey\":\"test-config-key\"}";
        UserAccount account = userAccountMapper.selectById(registerOrLogin("rag_config_admin").user().id());
        account.setRole("ADMIN");
        userAccountMapper.updateById(account);
        String admin = "Bearer " + authService.login(new LoginRequest("rag_config_admin", "pass123456")).token();
        String user = "Bearer " + registerOrLogin("rag_config_user").token();
        String probe = body.replace("{", "{\"kind\":\"embedding\",");
        mvc.perform(post(path + "/test").header("Authorization", user).contentType(MediaType.APPLICATION_JSON)
                        .content(probe)).andExpect(status().isForbidden());
        mvc.perform(post(path + "/test").header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                        .content(probe)).andExpect(jsonPath("$.code").value(0));
        for (var request : List.of(get(path), put(path).contentType(MediaType.APPLICATION_JSON).content(body), delete(path))) {
            mvc.perform(request.header("Authorization", user)).andExpect(status().isForbidden());
        }
        for (var request : List.of(get(path), put(path).contentType(MediaType.APPLICATION_JSON).content(body), delete(path))) {
            mvc.perform(request.header("Authorization", admin))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.hasApiKey").value(true))
                    .andExpect(jsonPath("$.data.embedding.model").value("demo"))
                    .andExpect(jsonPath("$.data.embedding.apiKey").doesNotExist())
                    .andExpect(jsonPath("$.data.apiKey").doesNotExist());
        }
        String error = mvc.perform(put(path).header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("test-model", "invalid-model")))
                .andExpect(jsonPath("$.code").value(10001)).andReturn().getResponse().getContentAsString();
        assertFalse(error.contains("test-config-key"));
    }

    @Test
    @DisplayName("完整闭环：空间权限、自动目录同步、发件箱回调、预览票据隔离、双向授权编辑、SSE会话持久化与离线降级")
    void fullRagKnowledgeBaseLifecycleAndSecurityFlow() throws Exception {
        AuthResponse alice = registerOrLogin("rag_alice");
        AuthResponse bob = registerOrLogin("rag_bob");
        AuthResponse charlie = registerOrLogin("rag_charlie");

        UserPrincipal alicePrincipal = new UserPrincipal(alice.user().id(), alice.user().username(), alice.user().role());

        // 1. 获取 /api/file/config 应暴露 ragEnabled = true
        mvc.perform(get("/api/file/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ragEnabled").value(true));

        // 2. alice 首次访问自动生成默认个人知识库，并配置自动同步目录 docs/wiki
        MvcResult listRes = mvc.perform(get("/api/kb").header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode kbs = objectMapper.readTree(listRes.getResponse().getContentAsString()).path("data");
        assertTrue(kbs.size() >= 1);
        String personalKbId = kbs.get(0).path("kbId").asText();

        mvc.perform(put("/api/kb/" + personalKbId)
                        .header("Authorization", "Bearer " + alice.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"autoFolders\":[\"docs/wiki\"]}"))
                .andExpect(status().isOk());

        // 上传到 docs/wiki/auto.md 应自动触发绑定与发件箱事件
        FileVO autoFile = fileStorageService.storeStream(
                "auto.md",
                "docs/wiki/auto.md",
                new ByteArrayInputStream("# 自动同步\n内容".getBytes(StandardCharsets.UTF_8)),
                alicePrincipal);
        assertEquals("PENDING", bindingMapper.findByKbAndFile(personalKbId, autoFile.fileId()).getIndexStatus());

        // 3. 创建团队知识库并添加 bob 为 VIEWER，charlie 非成员无权访问
        MvcResult createTeamRes = mvc.perform(post("/api/kb")
                        .header("Authorization", "Bearer " + alice.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"研发团队库\",\"description\":\"私有问答\",\"spaceType\":\"TEAM\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String teamKbId = objectMapper.readTree(createTeamRes.getResponse().getContentAsString())
                .path("data").path("kbId").asText();

        mvc.perform(post("/api/kb/" + teamKbId + "/members")
                        .header("Authorization", "Bearer " + alice.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_bob\",\"role\":\"VIEWER\"}"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/kb/" + teamKbId + "/files")
                        .header("Authorization", "Bearer " + charlie.token()))
                .andExpect(status().isForbidden());

        // 4. alice 上传一份文档并绑定到团队库
        byte[] initialBytes = "# 团队规范\n初始内容 v1".getBytes(StandardCharsets.UTF_8);
        FileVO teamDoc = fileStorageService.storeStream(
                "policy.md",
                "team/policy.md",
                new ByteArrayInputStream(initialBytes),
                alicePrincipal);

        mvc.perform(post("/api/kb/" + teamKbId + "/files")
                        .header("Authorization", "Bearer " + alice.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileIds\":[\"" + teamDoc.fileId() + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bound").value(1));

        // 绑定不支持格式的文件时仅计入 skipped，不写入 SKIPPED 绑定记录
        FileVO unsupportedVideo = fileStorageService.storeStream(
                "demo.mp4",
                "team/demo.mp4",
                new ByteArrayInputStream("video-bytes".getBytes(StandardCharsets.UTF_8)),
                alicePrincipal);
        mvc.perform(post("/api/kb/" + teamKbId + "/files")
                        .header("Authorization", "Bearer " + alice.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileIds\":[\"" + unsupportedVideo.fileId() + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bound").value(0))
                .andExpect(jsonPath("$.data.skipped").value(1));
        assertTrue(bindingMapper.findByKbAndFile(teamKbId, unsupportedVideo.fileId()) == null);

        // 5. Outbox 推送与内部接口密钥校验（scheduledDispatch 在启动 5s 后也可能已先推送）
        dispatcher.dispatchOnce();
        assertFalse(RECEIVED_EVENTS.isEmpty());
        String allReceived = String.join("\n", RECEIVED_EVENTS);
        assertTrue(allReceived.contains(teamDoc.fileId()));
        assertFalse(allReceived.contains(unsupportedVideo.fileId()));

        mvc.perform(get("/api/internal/rag/events"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/internal/rag/events")
                        .header(RagInternalAuthFilter.HEADER_SECRET, "wrong-secret"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/internal/rag/events?afterId=0&limit=50")
                        .header(RagInternalAuthFilter.HEADER_SECRET, "test-rag-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].eventType").value("BINDING_UPSERT"));

        mvc.perform(get("/api/internal/rag/files/" + teamDoc.fileId() + "/content")
                        .header(RagInternalAuthFilter.HEADER_SECRET, "test-rag-secret"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/internal/rag/bindings/" + teamKbId + "/" + teamDoc.fileId()))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/internal/rag/bindings/" + teamKbId + "/" + teamDoc.fileId())
                        .header(RagInternalAuthFilter.HEADER_SECRET, "test-rag-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(true))
                .andExpect(jsonPath("$.data.fileHash").value(teamDoc.fileHash()));

        // 回写索引状态
        mvc.perform(post("/api/internal/rag/index-status")
                        .header(RagInternalAuthFilter.HEADER_SECRET, "test-rag-secret")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kbId\":\"" + teamKbId + "\",\"fileId\":\"" + teamDoc.fileId()
                                + "\",\"fileHash\":\"" + teamDoc.fileHash()
                                + "\",\"indexStatus\":\"READY\",\"chunkCount\":2}"))
                .andExpect(status().isOk());
        KbFileBinding updatedBinding = bindingMapper.findByKbAndFile(teamKbId, teamDoc.fileId());
        assertEquals("READY", updatedBinding.getIndexStatus());
        assertEquals(2, updatedBinding.getChunkCount());

        // 6. 团队 VIEWER bob 可预览，但不能把 KB 票据混用于普通下载，也不能删除原文件
        MvcResult ticketRes = mvc.perform(get("/api/kb/" + teamKbId + "/files/" + teamDoc.fileId() + "/download-ticket")
                        .header("Authorization", "Bearer " + bob.token()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode ticketData = objectMapper.readTree(ticketRes.getResponse().getContentAsString()).path("data");
        String kbTicket = ticketData.path("ticket").asText();
        String kbUrl = ticketData.path("url").asText();

        MvcResult previewRes = mvc.perform(get(kbUrl + "&inline=true"))
                .andExpect(status().isOk())
                .andReturn();
        assertTrue(previewRes.getResponse().getContentAsString().contains("初始内容 v1"));

        // 严格隔离：KB 票据绝不能兑换普通下载端点
        mvc.perform(get("/api/file/" + teamDoc.fileId() + "/download?ticket=" + kbTicket))
                .andExpect(status().isUnauthorized());

        // bob 无法直接删除 alice 的原文件
        mvc.perform(delete("/api/file/" + teamDoc.fileId())
                        .header("Authorization", "Bearer " + bob.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10005));

        // 7. 双向主动授权编辑：未授权前 403 -> bob 申请 -> alice 批准 -> 在线文本编辑 & 二进制覆盖 -> 撤销后 403 -> alice 主动授权
        mvc.perform(put("/api/kb/" + teamKbId + "/files/" + teamDoc.fileId() + "/text")
                        .header("Authorization", "Bearer " + bob.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"未授权篡改\"}"))
                .andExpect(status().isForbidden());

        MvcResult reqRes = mvc.perform(post("/api/kb/" + teamKbId + "/files/" + teamDoc.fileId() + "/edit-requests")
                        .header("Authorization", "Bearer " + bob.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"补充接口文档\"}"))
                .andExpect(status().isOk())
                .andReturn();
        long grantId = objectMapper.readTree(reqRes.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        mvc.perform(get("/api/kb/edit-grants/pending-count")
                        .header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.count").value(1));

        mvc.perform(post("/api/kb/edit-grants/" + grantId + "/decide")
                        .header("Authorization", "Bearer " + alice.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approve\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"));

        long usedBefore = quotaService.usedBytesFor(alice.user().id());
        String newText = "# 团队规范\n已协作更新的内容 v2 — 增加了更长的详细说明";
        mvc.perform(put("/api/kb/" + teamKbId + "/files/" + teamDoc.fileId() + "/text")
                        .header("Authorization", "Bearer " + bob.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of("content", newText))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fileId").value(teamDoc.fileId()));

        FileInfo afterTextEdit = fileInfoMapper.selectById(
                bindingMapper.findByKbAndFile(teamKbId, teamDoc.fileId()) != null
                        ? fileStorageService.findDoneUnchecked(teamDoc.fileId()).getId()
                        : -1L);
        assertNotEquals(teamDoc.fileHash(), afterTextEdit.getFileHash());
        assertEquals(alice.user().id(), afterTextEdit.getOwnerId());
        long expectedDelta = newText.getBytes(StandardCharsets.UTF_8).length - initialBytes.length;
        assertEquals(usedBefore + expectedDelta, quotaService.usedBytesFor(alice.user().id()));

        // 二进制覆盖上传同样保留 fileId 并触发重索引；空文件覆盖上传直接拒绝
        MockMultipartFile emptyReplacement = new MockMultipartFile(
                "file", "policy.md", "text/markdown", new byte[0]);
        mvc.perform(multipart("/api/kb/" + teamKbId + "/files/" + teamDoc.fileId() + "/content")
                        .file(emptyReplacement)
                        .with(r -> {
                            r.setMethod("PUT");
                            return r;
                        })
                        .header("Authorization", "Bearer " + bob.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(43013));

        MockMultipartFile replacement = new MockMultipartFile(
                "file", "policy.md", "text/markdown", "# 团队规范 v3".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/kb/" + teamKbId + "/files/" + teamDoc.fileId() + "/content")
                        .file(replacement)
                        .with(r -> {
                            r.setMethod("PUT");
                            return r;
                        })
                        .header("Authorization", "Bearer " + bob.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fileId").value(teamDoc.fileId()));

        // 撤销后立即 403
        mvc.perform(delete("/api/kb/edit-grants/" + grantId)
                        .header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isOk());

        mvc.perform(put("/api/kb/" + teamKbId + "/files/" + teamDoc.fileId() + "/text")
                        .header("Authorization", "Bearer " + bob.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"撤销后编辑\"}"))
                .andExpect(status().isForbidden());

        // 所有者主动授权 -> bob 立即可编辑
        mvc.perform(post("/api/kb/" + teamKbId + "/files/" + teamDoc.fileId() + "/edit-grants")
                        .header("Authorization", "Bearer " + alice.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_bob\",\"reason\":\"长期协作者\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"));

        mvc.perform(put("/api/kb/" + teamKbId + "/files/" + teamDoc.fileId() + "/text")
                        .header("Authorization", "Bearer " + bob.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"# 团队规范 v4\"}"))
                .andExpect(status().isOk());

        // 8. 移出成员后，旧预览票据立即失效
        mvc.perform(delete("/api/kb/" + teamKbId + "/members/" + bob.user().id())
                        .header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isOk());
        mvc.perform(get(kbUrl))
                .andExpect(status().isUnauthorized());

        // 9. RAG 代理权限过滤 & 多轮 SSE 会话持久化 & 离线降级
        mvc.perform(post("/api/rag/search")
                        .header("Authorization", "Bearer " + charlie.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"规范\",\"kbIds\":[\"" + teamKbId + "\"]}"))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/rag/sessions")
                        .header("Authorization", "Bearer " + alice.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"尝试关闭严格模式\",\"kbIds\":[\"" + teamKbId + "\"],\"strictMode\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.strictMode").value(true));

        MvcResult chatRes = mvc.perform(post("/api/rag/chat/stream")
                        .header("Authorization", "Bearer " + alice.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"规范说了什么\",\"kbIds\":[\"" + teamKbId + "\"],\"strictMode\":true}"))
                .andExpect(status().isOk())
                .andReturn();
        // 等待异步 SSE 完成
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(chatRes))
                .andExpect(status().isOk());

        MvcResult sessListRes = mvc.perform(get("/api/rag/sessions")
                        .header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isOk())
                .andReturn();
        String sessionId = objectMapper.readTree(sessListRes.getResponse().getContentAsString())
                .path("data").get(0).path("sessionId").asText();

        mvc.perform(get("/api/rag/sessions/" + sessionId + "/messages")
                        .header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[1].role").value("assistant"))
                .andExpect(jsonPath("$.data[1].content").value("这是来自知识库的回答 [1]。"))
                .andExpect(jsonPath("$.data[1].citations[0].fileName").value("guide.md"));

        // 模拟移动、移入回收站、恢复均触发 Outbox 事件
        long eventsBeforeMove = outboxMapper.selectCount(null);
        folderService.moveFile(teamDoc.fileId(), "team/archived", "policy-v2.md", alicePrincipal);
        fileStorageService.moveToTrash(teamDoc.fileId(), alicePrincipal);
        fileStorageService.restoreFromTrash(teamDoc.fileId(), alicePrincipal);
        long eventsAfter = outboxMapper.selectCount(null);
        assertTrue(eventsAfter >= eventsBeforeMove + 3);
        List<RagOutboxEvent> latest = outboxMapper.findAfterId(0, 100);
        assertTrue(latest.stream().anyMatch(e -> "BINDING_REMOVE".equals(e.getEventType())));

        // 模拟 rag-service 离线 -> /api/rag/health 优雅降级返回 online=false
        STUB_ONLINE.set(false);
        mvc.perform(get("/api/rag/health").header("Authorization", "Bearer " + alice.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.online").value(false));
        STUB_ONLINE.set(true);

        // 验证 Outbox 历史清理：仅删除超过保留期且已 SENT 的事件，保留近期 SENT 和 PENDING 事件
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        RagOutboxEvent oldSent = new RagOutboxEvent();
        oldSent.setEventType("BINDING_UPSERT");
        oldSent.setKbId(teamKbId);
        oldSent.setPayload("{}");
        oldSent.setDeliveryStatus(RagOutboxEvent.DELIVERY_SENT);
        oldSent.setRetryCount(0);
        oldSent.setNextRetryAt(now.minusDays(10));
        oldSent.setCreatedAt(now.minusDays(10));
        oldSent.setSentAt(now.minusDays(10));
        outboxMapper.insert(oldSent);

        int cleaned = dispatcher.cleanupSentOutbox();
        assertTrue(cleaned >= 1);
        assertEquals(null, outboxMapper.selectById(oldSent.getId()));
        assertTrue(outboxMapper.selectCount(null) > 0);
    }

    @Test
    @DisplayName("解绑与发件箱写入处于同一事务：发件箱失败时回滚绑定，重试可成功入队移除事件")
    void unbindRollsBackBindingWhenOutboxWriteFails() throws Exception {
        AuthResponse owner = registerOrLogin("rag_unbind_owner");
        UserPrincipal ownerPrincipal = new UserPrincipal(owner.user().id(), owner.user().username(), owner.user().role());

        MvcResult listRes = mvc.perform(get("/api/kb").header("Authorization", "Bearer " + owner.token()))
                .andExpect(status().isOk())
                .andReturn();
        String kbId = objectMapper.readTree(listRes.getResponse().getContentAsString())
                .path("data").get(0).path("kbId").asText();

        FileVO doc = fileStorageService.storeStream(
                "unbind-tx.md",
                "tx/unbind-tx.md",
                new ByteArrayInputStream("# Tx".getBytes(StandardCharsets.UTF_8)),
                ownerPrincipal);
        mvc.perform(post("/api/kb/" + kbId + "/files")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileIds\":[\"" + doc.fileId() + "\"]}"))
                .andExpect(status().isOk());
        assertNotNull(bindingMapper.findByKbAndFile(kbId, doc.fileId()));

        jdbcTemplate.execute(
                "ALTER TABLE rag_outbox_event ADD CONSTRAINT chk_test_block_remove CHECK (event_type <> 'BINDING_REMOVE')");
        try {
            assertThrows(DataAccessException.class,
                    () -> bindingService.unbindFile(kbId, doc.fileId(), ownerPrincipal));
        } finally {
            jdbcTemplate.execute("ALTER TABLE rag_outbox_event DROP CONSTRAINT chk_test_block_remove");
        }

        // 发件箱写入失败后，绑定记录必须被回滚保留，重试才能补发删除通知
        assertNotNull(bindingMapper.findByKbAndFile(kbId, doc.fileId()));

        long removeBefore = outboxMapper.findAfterId(0, 500).stream()
                .filter(e -> "BINDING_REMOVE".equals(e.getEventType())
                        && kbId.equals(e.getKbId())
                        && doc.fileId().equals(e.getFileId()))
                .count();

        bindingService.unbindFile(kbId, doc.fileId(), ownerPrincipal);
        assertNull(bindingMapper.findByKbAndFile(kbId, doc.fileId()));

        long removeAfter = outboxMapper.findAfterId(0, 500).stream()
                .filter(e -> "BINDING_REMOVE".equals(e.getEventType())
                        && kbId.equals(e.getKbId())
                        && doc.fileId().equals(e.getFileId()))
                .count();
        assertEquals(removeBefore + 1, removeAfter);
    }

    @Test
    @DisplayName("团队库创建者被移除或降级后自动同步规则立即停用，且自动绑定查询复核管理员角色")
    void creatorRemovalAndDemotionDeactivatesAutoFoldersAndBlocksAutoBind() throws Exception {
        AuthResponse creator = registerOrLogin("rag_creator_removed");
        AuthResponse coAdmin = registerOrLogin("rag_coadmin_stays");
        UserPrincipal creatorPrincipal = new UserPrincipal(
                creator.user().id(), creator.user().username(), creator.user().role());

        // 1. 创建团队库并配置自动同步目录，同时添加另一名 ADMIN
        MvcResult createTeamRes = mvc.perform(post("/api/kb")
                        .header("Authorization", "Bearer " + creator.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"自动同步团队库\",\"spaceType\":\"TEAM\",\"autoFolders\":[\"team-auto\"]}"))
                .andExpect(status().isOk())
                .andReturn();
        String teamKbId = objectMapper.readTree(createTeamRes.getResponse().getContentAsString())
                .path("data").path("kbId").asText();

        mvc.perform(post("/api/kb/" + teamKbId + "/members")
                        .header("Authorization", "Bearer " + creator.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_coadmin_stays\",\"role\":\"ADMIN\"}"))
                .andExpect(status().isOk());

        // 2. 创建者先被降级为 VIEWER：自动同步目录应被清空且新上传不再自动入库
        mvc.perform(post("/api/kb/" + teamKbId + "/members")
                        .header("Authorization", "Bearer " + coAdmin.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_creator_removed\",\"role\":\"VIEWER\"}"))
                .andExpect(status().isOk());

        KbSpace afterDemote = spaceMapper.findByKbId(teamKbId);
        assertEquals("[]", afterDemote.getAutoFolders());

        FileVO afterDemoteFile = fileStorageService.storeStream(
                "demoted.md",
                "team-auto/demoted.md",
                new ByteArrayInputStream("# Demoted".getBytes(StandardCharsets.UTF_8)),
                creatorPrincipal);
        assertNull(bindingMapper.findByKbAndFile(teamKbId, afterDemoteFile.fileId()));

        // 3. 纵深防御：即使数据库残留旧 auto_folders，自动绑定查询也必须校验成员当前仍是 ADMIN
        afterDemote.setAutoFolders("[\"team-auto\"]");
        spaceMapper.updateById(afterDemote);
        assertTrue(spaceMapper.listWithAutoFoldersByOwner(creator.user().id()).stream()
                .noneMatch(s -> teamKbId.equals(s.getKbId())));

        FileVO staleRuleFile = fileStorageService.storeStream(
                "stale-rule.md",
                "team-auto/stale-rule.md",
                new ByteArrayInputStream("# StaleRule".getBytes(StandardCharsets.UTF_8)),
                creatorPrincipal);
        assertNull(bindingMapper.findByKbAndFile(teamKbId, staleRuleFile.fileId()));

        // 4. 恢复为 ADMIN 并重新开启规则 -> 再被彻底移出团队库 -> 规则停用且上传不再入库
        mvc.perform(post("/api/kb/" + teamKbId + "/members")
                        .header("Authorization", "Bearer " + coAdmin.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_creator_removed\",\"role\":\"ADMIN\"}"))
                .andExpect(status().isOk());
        mvc.perform(put("/api/kb/" + teamKbId)
                        .header("Authorization", "Bearer " + creator.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"autoFolders\":[\"team-auto\"]}"))
                .andExpect(status().isOk());

        mvc.perform(delete("/api/kb/" + teamKbId + "/members/" + creator.user().id())
                        .header("Authorization", "Bearer " + coAdmin.token()))
                .andExpect(status().isOk());

        KbSpace afterRemove = spaceMapper.findByKbId(teamKbId);
        assertEquals("[]", afterRemove.getAutoFolders());

        FileVO afterRemoveFile = fileStorageService.storeStream(
                "removed.md",
                "team-auto/removed.md",
                new ByteArrayInputStream("# Removed".getBytes(StandardCharsets.UTF_8)),
                creatorPrincipal);
        assertNull(bindingMapper.findByKbAndFile(teamKbId, afterRemoveFile.fileId()));
    }

    @Test
    @DisplayName("文件内容读取接口在物理文件缺失或绑定失效时返回非 2xx HTTP 状态码")
    void contentDownloadReturnsNon2xxOnMissingFileOrUnbound() throws Exception {
        AuthResponse owner = registerOrLogin("rag_content_err_owner");
        UserPrincipal ownerPrincipal = new UserPrincipal(owner.user().id(), owner.user().username(), owner.user().role());

        MvcResult listRes = mvc.perform(get("/api/kb").header("Authorization", "Bearer " + owner.token()))
                .andExpect(status().isOk())
                .andReturn();
        String kbId = objectMapper.readTree(listRes.getResponse().getContentAsString())
                .path("data").get(0).path("kbId").asText();

        FileVO doc = fileStorageService.storeStream(
                "missing-physical.md",
                "err/missing-physical.md",
                new ByteArrayInputStream("# Will vanish".getBytes(StandardCharsets.UTF_8)),
                ownerPrincipal);
        mvc.perform(post("/api/kb/" + kbId + "/files")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileIds\":[\"" + doc.fileId() + "\"]}"))
                .andExpect(status().isOk());

        // 模拟底层存储物理文件缺失 -> 20006 应返回 HTTP 500 而非 HTTP 200
        FileInfo stored = fileStorageService.findDoneUnchecked(doc.fileId());
        assertNotNull(stored);
        storageBackend.delete(stored.getStoragePath());

        mvc.perform(get("/api/kb/" + kbId + "/files/" + doc.fileId() + "/content")
                        .header("Authorization", "Bearer " + owner.token()))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(20006));

        mvc.perform(get("/api/file/" + doc.fileId() + "/download")
                        .header("Authorization", "Bearer " + owner.token()))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(20006));

        // 解绑后请求知识库内容 -> 43005 应返回 HTTP 404；内部绑定状态接口也应返回 active=false
        bindingService.unbindFile(kbId, doc.fileId(), ownerPrincipal);
        mvc.perform(get("/api/internal/rag/bindings/" + kbId + "/" + doc.fileId())
                        .header(RagInternalAuthFilter.HEADER_SECRET, "test-rag-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(false));
        mvc.perform(get("/api/kb/" + kbId + "/files/" + doc.fileId() + "/content")
                        .header("Authorization", "Bearer " + owner.token()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(43005));
    }

    @Test
    @DisplayName("H1: 内部索引下载端点拒绝未绑定文件与非索引白名单格式")
    void internalDownloadRejectsUnboundAndUnsupportedFiles() throws Exception {
        AuthResponse owner = registerOrLogin("rag_h1_owner");
        UserPrincipal ownerPrincipal = new UserPrincipal(owner.user().id(), owner.user().username(), owner.user().role());

        FileVO unboundPrivate = fileStorageService.storeStream(
                "secret.md",
                "private/secret.md",
                new ByteArrayInputStream("# Private".getBytes(StandardCharsets.UTF_8)),
                ownerPrincipal);

        // 未绑定到任何 KB 的私有文件，即便持有内部密钥也必须返回 404 / 43005
        mvc.perform(get("/api/internal/rag/files/" + unboundPrivate.fileId() + "/content")
                        .header(RagInternalAuthFilter.HEADER_SECRET, "test-rag-secret"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(43005));

        // 即使数据库中存在非法格式的绑定记录，内部下载也必须校验扩展名白名单
        MvcResult listRes = mvc.perform(get("/api/kb").header("Authorization", "Bearer " + owner.token()))
                .andExpect(status().isOk())
                .andReturn();
        String kbId = objectMapper.readTree(listRes.getResponse().getContentAsString())
                .path("data").get(0).path("kbId").asText();

        FileVO binFile = fileStorageService.storeStream(
                "payload.bin",
                "private/payload.bin",
                new ByteArrayInputStream("binary-data".getBytes(StandardCharsets.UTF_8)),
                ownerPrincipal);
        KbFileBinding manualRow = new KbFileBinding();
        manualRow.setKbId(kbId);
        manualRow.setFileId(binFile.fileId());
        manualRow.setFileHash(binFile.fileHash());
        manualRow.setFileName(binFile.fileName());
        manualRow.setRelativePath(binFile.relativePath());
        manualRow.setOwnerId(owner.user().id());
        manualRow.setBindSource(KbFileBinding.SOURCE_MANUAL);
        manualRow.setIndexStatus(KbFileBinding.STATUS_PENDING);
        manualRow.setChunkCount(0);
        manualRow.setActive(1);
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        manualRow.setCreateTime(now);
        manualRow.setUpdateTime(now);
        bindingMapper.insert(manualRow);

        mvc.perform(get("/api/internal/rag/files/" + binFile.fileId() + "/content")
                        .header(RagInternalAuthFilter.HEADER_SECRET, "test-rag-secret"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(43008));
    }

    @Test
    @DisplayName("H2 & M4: 重复授权撤销不可绕过、过期时间校验及 DecideGrantRequest 必填校验")
    void duplicateGrantRevokeNotBypassedAndDecideValidation() throws Exception {
        AuthResponse owner = registerOrLogin("rag_h2_owner");
        AuthResponse grantee = registerOrLogin("rag_h2_grantee");
        UserPrincipal ownerPrincipal = new UserPrincipal(owner.user().id(), owner.user().username(), owner.user().role());

        MvcResult createRes = mvc.perform(post("/api/kb")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"授权测试库\",\"spaceType\":\"TEAM\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String kbId = objectMapper.readTree(createRes.getResponse().getContentAsString())
                .path("data").path("kbId").asText();

        mvc.perform(post("/api/kb/" + kbId + "/members")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_h2_grantee\",\"role\":\"VIEWER\"}"))
                .andExpect(status().isOk());

        FileVO doc = fileStorageService.storeStream(
                "grant.md",
                "g/grant.md",
                new ByteArrayInputStream("# Grant".getBytes(StandardCharsets.UTF_8)),
                ownerPrincipal);
        mvc.perform(post("/api/kb/" + kbId + "/files")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileIds\":[\"" + doc.fileId() + "\"]}"))
                .andExpect(status().isOk());

        // 过期时间早于当前时间必须拒绝
        String past = java.time.LocalDateTime.now().minusMinutes(5).withNano(0).toString();
        mvc.perform(post("/api/kb/" + kbId + "/files/" + doc.fileId() + "/edit-grants")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_h2_grantee\",\"expiresAt\":\"" + past + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));

        // 连续两次主动授权（第一次长期，第二次短期）：旧记录必须被撤销，撤销最新记录后立刻失去编辑权限
        mvc.perform(post("/api/kb/" + kbId + "/files/" + doc.fileId() + "/edit-grants")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_h2_grantee\",\"reason\":\"grant-1\"}"))
                .andExpect(status().isOk());

        String future = java.time.LocalDateTime.now().plusHours(2).withNano(0).toString();
        MvcResult g2Res = mvc.perform(post("/api/kb/" + kbId + "/files/" + doc.fileId() + "/edit-grants")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_h2_grantee\",\"reason\":\"grant-2\",\"expiresAt\":\"" + future + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        long secondGrantId = objectMapper.readTree(g2Res.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        List<KbEditGrant> approved = grantMapper.findApprovedForUser(kbId, doc.fileId(), grantee.user().id());
        assertEquals(1, approved.size());
        assertEquals(secondGrantId, approved.get(0).getId());

        mvc.perform(delete("/api/kb/edit-grants/" + secondGrantId)
                        .header("Authorization", "Bearer " + owner.token()))
                .andExpect(status().isOk());

        assertTrue(grantMapper.findApprovedForUser(kbId, doc.fileId(), grantee.user().id()).isEmpty());
        mvc.perform(put("/api/kb/" + kbId + "/files/" + doc.fileId() + "/text")
                        .header("Authorization", "Bearer " + grantee.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"revoked-edit\"}"))
                .andExpect(status().isForbidden());

        // DecideGrantRequest 缺 approve 字段应返回参数校验错误（10001）而非静默拒绝申请
        MvcResult reqRes = mvc.perform(post("/api/kb/" + kbId + "/files/" + doc.fileId() + "/edit-requests")
                        .header("Authorization", "Bearer " + grantee.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"check-decide\"}"))
                .andExpect(status().isOk())
                .andReturn();
        long reqGrantId = objectMapper.readTree(reqRes.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        mvc.perform(post("/api/kb/edit-grants/" + reqGrantId + "/decide")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
        assertEquals(KbEditGrant.STATUS_PENDING, grantMapper.selectById(reqGrantId).getStatus());
    }

    @Test
    @DisplayName("H3: 非创建者的系统管理员不能新增 autoFolders，仅允许清空止损")
    void nonCreatorAdminCannotSetAutoFoldersButCanClear() throws Exception {
        AuthResponse creator = registerOrLogin("rag_h3_creator");
        AuthResponse sysAdmin = registerOrLogin("rag_h3_sysadmin");
        // 将 sysAdmin 提升为系统 ADMIN
        UserAccount adminAcc = userAccountMapper.selectById(sysAdmin.user().id());
        adminAcc.setRole("ADMIN");
        userAccountMapper.updateById(adminAcc);
        AuthResponse adminLogin = authService.login(new LoginRequest("rag_h3_sysadmin", "pass123456"));

        MvcResult createRes = mvc.perform(post("/api/kb")
                        .header("Authorization", "Bearer " + creator.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"H3测试库\",\"spaceType\":\"TEAM\",\"autoFolders\":[\"initial\"]}"))
                .andExpect(status().isOk())
                .andReturn();
        String kbId = objectMapper.readTree(createRes.getResponse().getContentAsString())
                .path("data").path("kbId").asText();

        mvc.perform(post("/api/kb/" + kbId + "/members")
                        .header("Authorization", "Bearer " + creator.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_h3_sysadmin\",\"role\":\"ADMIN\"}"))
                .andExpect(status().isOk());

        // 系统管理员非创建者，尝试新增/修改 autoFolders 必须被 403 拒绝
        mvc.perform(put("/api/kb/" + kbId)
                        .header("Authorization", "Bearer " + adminLogin.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"autoFolders\":[\"hijacked\"]}"))
                .andExpect(status().isForbidden());

        // 系统管理员清空 autoFolders 止损允许放行
        mvc.perform(put("/api/kb/" + kbId)
                        .header("Authorization", "Bearer " + adminLogin.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"autoFolders\":[]}"))
                .andExpect(status().isOk());
        assertEquals("[]", spaceMapper.findByKbId(kbId).getAutoFolders());
    }

    @Test
    @DisplayName("H4 & H13 & H14 & M2 & M1 & M3: 内部鉴权限流、SSE异常JSON、RAG关闭拦截、乐观锁、移出目录解绑与删成员清理")
    void ragHardeningEndToEndChecks() throws Exception {
        AuthResponse owner = registerOrLogin("rag_hardening_owner");
        AuthResponse member = registerOrLogin("rag_hardening_member");
        UserPrincipal ownerPrincipal = new UserPrincipal(owner.user().id(), owner.user().username(), owner.user().role());
        UserPrincipal memberPrincipal = new UserPrincipal(member.user().id(), member.user().username(), member.user().role());

        // 1. H14: SSE 端点抛参数校验异常 / 权限异常时返回 JSON 而非 HTTP 406
        mvc.perform(post("/api/rag/chat/stream")
                        .header("Authorization", "Bearer " + owner.token())
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(10001));

        mvc.perform(post("/api/rag/chat/stream")
                        .header("Authorization", "Bearer " + owner.token())
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"hi\",\"kbIds\":[\"non-existent-kb\"]}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40003));

        // 2. M2: saveText 乐观锁 expectedFileHash 冲突返回 43013，匹配则成功
        MvcResult createTeam = mvc.perform(post("/api/kb")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"加固团队库\",\"spaceType\":\"TEAM\",\"autoFolders\":[\"auto-sync\"]}"))
                .andExpect(status().isOk())
                .andReturn();
        String teamKbId = objectMapper.readTree(createTeam.getResponse().getContentAsString())
                .path("data").path("kbId").asText();

        FileVO autoDoc = fileStorageService.storeStream(
                "note.md",
                "auto-sync/note.md",
                new ByteArrayInputStream("# v1".getBytes(StandardCharsets.UTF_8)),
                ownerPrincipal);
        assertEquals(1, bindingMapper.findByKbAndFile(teamKbId, autoDoc.fileId()).getActive());

        // 乐观锁冲突
        mvc.perform(put("/api/kb/" + teamKbId + "/files/" + autoDoc.fileId() + "/text")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"# stale\",\"expectedFileHash\":\"0000000000000000000000000000000000000000000000000000000000000000\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(43013));

        // 乐观锁匹配
        mvc.perform(put("/api/kb/" + teamKbId + "/files/" + autoDoc.fileId() + "/text")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"# v2\",\"expectedFileHash\":\"" + autoDoc.fileHash() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        // 覆盖成功后迟到的旧事件不能回写绑定，也不能产生新的索引任务。
        String currentHash = fileStorageService.findDoneUnchecked(autoDoc.fileId()).getFileHash();
        long beforeStaleEvent = outboxMapper.selectCount(null);
        bindingService.onFileLifecycle(new FileLifecycleEvent(FileLifecycleEvent.Type.UPDATED,
                autoDoc.fileId(), ownerPrincipal.id(), "note.md", "auto-sync/note.md", autoDoc.fileHash(), 4L));
        assertEquals(currentHash, bindingMapper.findByKbAndFile(teamKbId, autoDoc.fileId()).getFileHash());
        assertEquals(beforeStaleEvent, outboxMapper.selectCount(null));

        fileStorageService.moveToTrash(autoDoc.fileId(), ownerPrincipal);
        fileStorageService.restoreFromTrash(autoDoc.fileId(), ownerPrincipal);
        assertEquals(1, bindingMapper.findByKbAndFile(teamKbId, autoDoc.fileId()).getActive());

        // 移出自动目录的文件在回收站恢复后应保持解绑。
        folderService.moveFile(autoDoc.fileId(), "other-dir", "note.md", ownerPrincipal);
        assertEquals(0, bindingMapper.findByKbAndFile(teamKbId, autoDoc.fileId()).getActive());
        fileStorageService.moveToTrash(autoDoc.fileId(), ownerPrincipal);
        fileStorageService.restoreFromTrash(autoDoc.fileId(), ownerPrincipal);
        assertEquals(0, bindingMapper.findByKbAndFile(teamKbId, autoDoc.fileId()).getActive());

        // 4. M3: 成员被移出团队库时，其名下绑定在该库的文件应自动解绑
        mvc.perform(post("/api/kb/" + teamKbId + "/members")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_hardening_member\",\"role\":\"EDITOR\"}"))
                .andExpect(status().isOk());

        FileVO memberDoc = fileStorageService.storeStream(
                "member-doc.md",
                "m/member-doc.md",
                new ByteArrayInputStream("# Member Doc".getBytes(StandardCharsets.UTF_8)),
                memberPrincipal);
        mvc.perform(post("/api/kb/" + teamKbId + "/files")
                        .header("Authorization", "Bearer " + member.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileIds\":[\"" + memberDoc.fileId() + "\"]}"))
                .andExpect(status().isOk());
        assertNotNull(bindingMapper.findByKbAndFile(teamKbId, memberDoc.fileId()));

        mvc.perform(delete("/api/kb/" + teamKbId + "/members/" + member.user().id())
                        .header("Authorization", "Bearer " + owner.token()))
                .andExpect(status().isOk());
        assertNull(bindingMapper.findByKbAndFile(teamKbId, memberDoc.fileId()));

        // 5. H4: RagInternalAuthFilter 对连续错误密钥按 IP 限流返回 429（使用独立测试 IP 避免影响 127.0.0.1）
        for (int i = 0; i < RagInternalAuthFilter.AUTH_FAIL_LIMIT_PER_MINUTE; i++) {
            mvc.perform(get("/api/internal/rag/events")
                            .with(r -> {
                                r.setRemoteAddr("198.51.100.77");
                                return r;
                            })
                            .header(RagInternalAuthFilter.HEADER_SECRET, "bad-" + i))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(get("/api/internal/rag/events")
                        .with(r -> {
                            r.setRemoteAddr("198.51.100.77");
                            return r;
                        })
                        .header(RagInternalAuthFilter.HEADER_SECRET, "bad-final"))
                .andExpect(status().isTooManyRequests());

        // 6. H13: RAG 关闭时拦截 /api/kb/** 和 /api/rag/sessions 返回 43012，但 /api/rag/health 仍可用
        boolean prevEnabled = ragProperties.isEnabled();
        try {
            ragProperties.setEnabled(false);
            mvc.perform(get("/api/kb").header("Authorization", "Bearer " + owner.token()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(43012));
            mvc.perform(get("/api/rag/sessions").header("Authorization", "Bearer " + owner.token()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(43012));
            mvc.perform(get("/api/rag/health").header("Authorization", "Bearer " + owner.token()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.enabled").value(false));
        } finally {
            ragProperties.setEnabled(prevEnabled);
        }
    }

    @Test
    @DisplayName("P1: 关闭 RAG 期间删除已绑定文档，重新启用后检索前先同步排空删除事件并过滤失效命中")
    void disabledRagDeletionIsRecordedAndFlushedBeforeSearch() throws Exception {
        AuthResponse owner = registerOrLogin("rag_disabled_del_owner");
        UserPrincipal ownerPrincipal = new UserPrincipal(owner.user().id(), owner.user().username(), owner.user().role());

        MvcResult createRes = mvc.perform(post("/api/kb")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"暂停期间删档库\",\"spaceType\":\"TEAM\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String kbId = objectMapper.readTree(createRes.getResponse().getContentAsString())
                .path("data").path("kbId").asText();

        FileVO deletedDoc = fileStorageService.storeStream(
                "obsolete.md",
                "d/obsolete.md",
                new ByteArrayInputStream("# 旧正文".getBytes(StandardCharsets.UTF_8)),
                ownerPrincipal);
        FileVO activeDoc = fileStorageService.storeStream(
                "current.md",
                "d/current.md",
                new ByteArrayInputStream("# 新正文".getBytes(StandardCharsets.UTF_8)),
                ownerPrincipal);
        mvc.perform(post("/api/kb/" + kbId + "/files")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileIds\":[\"" + deletedDoc.fileId() + "\",\"" + activeDoc.fileId() + "\"]}"))
                .andExpect(status().isOk());
        dispatcher.dispatchOnce();

        // 关闭 RAG 期间删除文档：仍应写入 BINDING_REMOVE 待投递表，但暂停推送
        ragProperties.setEnabled(false);
        try {
            fileStorageService.delete(deletedDoc.fileId(), ownerPrincipal);
            assertNull(bindingMapper.findByKbAndFile(kbId, deletedDoc.fileId()));
            assertFalse(outboxMapper.findPendingRemovalsByKbIds(List.of(kbId), 10).isEmpty());
            assertEquals(0, dispatcher.dispatchOnce());
        } finally {
            ragProperties.setEnabled(true);
        }

        // 重新启用后立即检索：必须先 sync=true 排空删除事件再查 /internal/search，且过滤失效命中
        List<String> callOrder = new ArrayList<>();
        AtomicReference<Boolean> failEvents = new AtomicReference<>(true);
        HttpServer orderServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        orderServer.createContext("/internal/events", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            callOrder.add("events:" + ex.getRequestURI().getQuery() + ":" + body);
            if (failEvents.get()) {
                ex.sendResponseHeaders(503, -1);
                ex.close();
                return;
            }
            byte[] resp = "{\"accepted\":1}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        orderServer.createContext("/internal/search", ex -> {
            ex.getRequestBody().readAllBytes();
            callOrder.add("search");
            byte[] resp = ("{\"hits\":["
                    + "{\"index\":1,\"kbId\":\"" + kbId + "\",\"fileId\":\"" + deletedDoc.fileId() + "\",\"fileName\":\"obsolete.md\",\"relativePath\":\"d/obsolete.md\",\"pageNo\":null,\"heading\":\"\",\"snippet\":\"旧正文\",\"score\":0.9,\"retrievalMode\":\"HYBRID\"},"
                    + "{\"index\":2,\"kbId\":\"" + kbId + "\",\"fileId\":\"" + activeDoc.fileId() + "\",\"fileName\":\"current.md\",\"relativePath\":\"d/current.md\",\"pageNo\":null,\"heading\":\"\",\"snippet\":\"新正文\",\"score\":0.8,\"retrievalMode\":\"HYBRID\"}"
                    + "]}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        orderServer.start();

        String prevBaseUrl = ragProperties.getBaseUrl();
        try {
            ragProperties.setBaseUrl("http://127.0.0.1:" + orderServer.getAddress().getPort());

            // 同步删除失败时阻断检索（Fail-Closed）
            mvc.perform(post("/api/rag/search")
                            .header("Authorization", "Bearer " + owner.token())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"query\":\"旧正文\",\"kbIds\":[\"" + kbId + "\"]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(50301));
            assertEquals(1, callOrder.size());
            assertTrue(callOrder.get(0).startsWith("events:sync=true:"));

            callOrder.clear();
            failEvents.set(false);
            mvc.perform(post("/api/rag/search")
                            .header("Authorization", "Bearer " + owner.token())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"query\":\"正文\",\"kbIds\":[\"" + kbId + "\"]}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].fileId").value(activeDoc.fileId()));

            assertEquals(2, callOrder.size());
            assertTrue(callOrder.get(0).startsWith("events:sync=true:"));
            assertTrue(callOrder.get(0).contains(deletedDoc.fileId()));
            assertEquals("search", callOrder.get(1));
            assertTrue(outboxMapper.findPendingRemovalsByKbIds(List.of(kbId), 10).isEmpty());
        } finally {
            ragProperties.setBaseUrl(prevBaseUrl);
            orderServer.stop(0);
        }
    }

    @Test
    @DisplayName("P1: 内部鉴权过滤器拒绝大小写变体的占位密钥")
    void internalAuthFilterRejectsPlaceholderSecretCaseInsensitively() throws Exception {
        String prevSecret = ragProperties.getInternalSecret();
        try {
            ragProperties.setInternalSecret("CHANGE-ME-LOCAL-SECRET");
            mvc.perform(get("/api/internal/rag/events")
                            .header(RagInternalAuthFilter.HEADER_SECRET, "CHANGE-ME-LOCAL-SECRET"))
                    .andExpect(status().isForbidden());
        } finally {
            ragProperties.setInternalSecret(prevSecret);
        }
    }

    @Test
    @DisplayName("P2: 两人并发打开同一文档编辑时，后保存者因 expectedFileHash 失配被 43013 拦截")
    void concurrentTextEditsDetectHashConflictUnderLock() throws Exception {
        AuthResponse owner = registerOrLogin("rag_conc_edit_owner");
        AuthResponse editor = registerOrLogin("rag_conc_edit_editor");
        UserPrincipal ownerPrincipal = new UserPrincipal(owner.user().id(), owner.user().username(), owner.user().role());

        MvcResult createRes = mvc.perform(post("/api/kb")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"并发编辑库\",\"spaceType\":\"TEAM\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String kbId = objectMapper.readTree(createRes.getResponse().getContentAsString())
                .path("data").path("kbId").asText();

        mvc.perform(post("/api/kb/" + kbId + "/members")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_conc_edit_editor\",\"role\":\"VIEWER\"}"))
                .andExpect(status().isOk());

        FileVO doc = fileStorageService.storeStream(
                "shared.md",
                "s/shared.md",
                new ByteArrayInputStream("initial v1".getBytes(StandardCharsets.UTF_8)),
                ownerPrincipal);
        mvc.perform(post("/api/kb/" + kbId + "/files")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileIds\":[\"" + doc.fileId() + "\"]}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/kb/" + kbId + "/files/" + doc.fileId() + "/edit-grants")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"rag_conc_edit_editor\"}"))
                .andExpect(status().isOk());

        String openedHash = doc.fileHash();
        mvc.perform(put("/api/kb/" + kbId + "/files/" + doc.fileId() + "/text")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"saved by A\",\"expectedFileHash\":\"" + openedHash + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mvc.perform(put("/api/kb/" + kbId + "/files/" + doc.fileId() + "/text")
                        .header("Authorization", "Bearer " + editor.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"saved by B\",\"expectedFileHash\":\"" + openedHash + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(43013));

        MvcResult contentRes = mvc.perform(get("/api/kb/" + kbId + "/files/" + doc.fileId() + "/content")
                        .header("Authorization", "Bearer " + owner.token()))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals("saved by A", contentRes.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("P2: 知识库流式覆盖上传支持超过 6MB 全局 multipart 上限的文件并拦截空文件与超限流")
    void streamingOverwriteHandlesLargeFilesAndEnforcesBounds() throws Exception {
        AuthResponse owner = registerOrLogin("rag_stream_overwrite_owner");
        UserPrincipal ownerPrincipal = new UserPrincipal(owner.user().id(), owner.user().username(), owner.user().role());

        MvcResult listRes = mvc.perform(get("/api/kb").header("Authorization", "Bearer " + owner.token()))
                .andExpect(status().isOk())
                .andReturn();
        String kbId = objectMapper.readTree(listRes.getResponse().getContentAsString())
                .path("data").get(0).path("kbId").asText();

        FileVO doc = fileStorageService.storeStream(
                "manual.pdf",
                "docs/manual.pdf",
                new ByteArrayInputStream("initial-pdf".getBytes(StandardCharsets.UTF_8)),
                ownerPrincipal);
        mvc.perform(post("/api/kb/" + kbId + "/files")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileIds\":[\"" + doc.fileId() + "\"]}"))
                .andExpect(status().isOk());

        byte[] sevenMb = new byte[7 * 1024 * 1024];
        sevenMb[0] = '%';
        sevenMb[1] = 'P';
        sevenMb[2] = 'D';
        sevenMb[3] = 'F';
        mvc.perform(put("/api/kb/" + kbId + "/files/" + doc.fileId() + "/content")
                        .queryParam("expectedFileHash", doc.fileHash())
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(sevenMb))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.fileSize").value(sevenMb.length));

        mvc.perform(put("/api/kb/" + kbId + "/files/" + doc.fileId() + "/content")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(new byte[0]))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(43013));

        long prevMax = ragProperties.getMaxIndexFileBytes();
        try {
            ragProperties.setMaxIndexFileBytes(1024L);
            BizException ex = assertThrows(BizException.class, () -> editGrantService.overwriteFile(
                    kbId, doc.fileId(), new ByteArrayInputStream(new byte[2048]), -1L, null, ownerPrincipal));
            assertEquals(43014, ex.getCode());
        } finally {
            ragProperties.setMaxIndexFileBytes(prevMax);
        }
    }

    @Test
    @DisplayName("P2: 并发降级与移除不同管理员时由知识库行锁串行化，绝不出现零管理员")
    void concurrentAdminDemotionAndRemovalNeverLeavesZeroAdmins() throws Exception {
        AuthResponse admin1 = registerOrLogin("rag_conc_admin1");
        AuthResponse admin2 = registerOrLogin("rag_conc_admin2");
        UserPrincipal p1 = new UserPrincipal(admin1.user().id(), admin1.user().username(), admin1.user().role());
        UserPrincipal p2 = new UserPrincipal(admin2.user().id(), admin2.user().username(), admin2.user().role());

        MvcResult createRes = mvc.perform(post("/api/kb")
                        .header("Authorization", "Bearer " + admin1.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"管理员并发保护库\",\"spaceType\":\"TEAM\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String kbId = objectMapper.readTree(createRes.getResponse().getContentAsString())
                .path("data").path("kbId").asText();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 3; round++) {
                // 场景 A：两名管理员并发自我降级（后执行者仍为管理员，必须触发 43004 拦截）
                spaceService.upsertMember(kbId, new UpsertMemberRequest("rag_conc_admin2", "ADMIN"), p1);
                spaceService.upsertMember(kbId, new UpsertMemberRequest("rag_conc_admin1", "ADMIN"), p2);
                assertEquals(2, memberMapper.countAdmins(kbId));

                CyclicBarrier barrier = new CyclicBarrier(2);
                AtomicInteger successes = new AtomicInteger();
                AtomicInteger lastAdminRejects = new AtomicInteger();

                Future<?> f1 = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        spaceService.upsertMember(kbId, new UpsertMemberRequest("rag_conc_admin1", "VIEWER"), p1);
                        successes.incrementAndGet();
                    } catch (BizException ex) {
                        if (ex.getCode() == 43004) {
                            lastAdminRejects.incrementAndGet();
                        } else {
                            throw ex;
                        }
                    }
                    return null;
                });
                Future<?> f2 = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        spaceService.upsertMember(kbId, new UpsertMemberRequest("rag_conc_admin2", "VIEWER"), p2);
                        successes.incrementAndGet();
                    } catch (BizException ex) {
                        if (ex.getCode() == 43004) {
                            lastAdminRejects.incrementAndGet();
                        } else {
                            throw ex;
                        }
                    }
                    return null;
                });

                f1.get(10, TimeUnit.SECONDS);
                f2.get(10, TimeUnit.SECONDS);
                assertEquals(1, successes.get());
                assertEquals(1, lastAdminRejects.get());
                assertEquals(1, memberMapper.countAdmins(kbId));

                // 场景 B：两名管理员并发互相移除/降级（仅一人成功，另一人被拒绝，绝不出现零管理员）
                if (memberMapper.findByKbAndUser(kbId, admin1.user().id()) == null
                        || !"ADMIN".equals(memberMapper.findByKbAndUser(kbId, admin1.user().id()).getRole())) {
                    spaceService.upsertMember(kbId, new UpsertMemberRequest("rag_conc_admin1", "ADMIN"), p2);
                }
                if (memberMapper.findByKbAndUser(kbId, admin2.user().id()) == null
                        || !"ADMIN".equals(memberMapper.findByKbAndUser(kbId, admin2.user().id()).getRole())) {
                    spaceService.upsertMember(kbId, new UpsertMemberRequest("rag_conc_admin2", "ADMIN"), p1);
                }
                assertEquals(2, memberMapper.countAdmins(kbId));

                CyclicBarrier crossBarrier = new CyclicBarrier(2);
                AtomicInteger crossSuccess = new AtomicInteger();
                AtomicInteger crossRejected = new AtomicInteger();

                Future<?> c1 = pool.submit(() -> {
                    crossBarrier.await(5, TimeUnit.SECONDS);
                    try {
                        spaceService.upsertMember(kbId, new UpsertMemberRequest("rag_conc_admin2", "VIEWER"), p1);
                        crossSuccess.incrementAndGet();
                    } catch (BizException | AuthException ex) {
                        crossRejected.incrementAndGet();
                    }
                    return null;
                });
                Future<?> c2 = pool.submit(() -> {
                    crossBarrier.await(5, TimeUnit.SECONDS);
                    try {
                        spaceService.removeMember(kbId, admin1.user().id(), p2);
                        crossSuccess.incrementAndGet();
                    } catch (BizException | AuthException ex) {
                        crossRejected.incrementAndGet();
                    }
                    return null;
                });

                c1.get(10, TimeUnit.SECONDS);
                c2.get(10, TimeUnit.SECONDS);
                assertEquals(1, crossSuccess.get());
                assertEquals(1, crossRejected.get());
                assertEquals(1, memberMapper.countAdmins(kbId));

                // 恢复 p1/p2 为双管理员以便下一轮验证
                if (memberMapper.findByKbAndUser(kbId, admin1.user().id()) == null) {
                    spaceService.upsertMember(kbId, new UpsertMemberRequest("rag_conc_admin1", "ADMIN"), p2);
                } else {
                    spaceService.upsertMember(kbId, new UpsertMemberRequest("rag_conc_admin2", "ADMIN"), p1);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("P2: 同用户同路径同内容重复调用秒传 init 保持幂等，复用原 fileId 且不重复计入配额")
    void samePathInstantUploadIsIdempotentWithoutDoubleQuota() throws Exception {
        AuthResponse owner = registerOrLogin("rag_idempotent_init_owner");
        UserPrincipal ownerPrincipal = new UserPrincipal(owner.user().id(), owner.user().username(), owner.user().role());

        byte[] content = "idempotent-instant-upload".getBytes(StandardCharsets.UTF_8);
        FileVO original = fileStorageService.storeStream(
                "spec.md",
                "docs/spec.md",
                new ByteArrayInputStream(content),
                ownerPrincipal);
        long usedAfterFirst = quotaService.usedBytesFor(owner.user().id());

        String bodySamePath = objectMapper.writeValueAsString(java.util.Map.of(
                "fileName", "spec.md",
                "fileSize", content.length,
                "fileHash", original.fileHash(),
                "relativePath", "docs/spec.md"));
        mvc.perform(post("/api/file/init")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bodySamePath))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.instant").value(true))
                .andExpect(jsonPath("$.data.fileId").value(original.fileId()));
        assertEquals(usedAfterFirst, quotaService.usedBytesFor(owner.user().id()));

        // 不同路径仍应新建逻辑记录并计入配额
        String bodyOtherPath = objectMapper.writeValueAsString(java.util.Map.of(
                "fileName", "spec.md",
                "fileSize", content.length,
                "fileHash", original.fileHash(),
                "relativePath", "backup/spec.md"));
        MvcResult otherRes = mvc.perform(post("/api/file/init")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bodyOtherPath))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.instant").value(true))
                .andReturn();
        String otherFileId = objectMapper.readTree(otherRes.getResponse().getContentAsString())
                .path("data").path("fileId").asText();
        assertNotEquals(original.fileId(), otherFileId);
        assertEquals(usedAfterFirst + content.length, quotaService.usedBytesFor(owner.user().id()));
    }

    @Test
    @DisplayName("P1: 定时任务先投递删除事件且 Python 清理尚未完成时发起流式问答，必须等待清理完成后再回答且绝不引用已删文档")
    void scheduledDispatchInFlightBlocksStreamChatUntilCleanupCompletes() throws Exception {
        AuthResponse owner = registerOrLogin("rag_sched_del_chat_owner");
        UserPrincipal ownerPrincipal = new UserPrincipal(owner.user().id(), owner.user().username(), owner.user().role());

        MvcResult createRes = mvc.perform(post("/api/kb")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"定时删档并发问答库\",\"spaceType\":\"TEAM\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String kbId = objectMapper.readTree(createRes.getResponse().getContentAsString())
                .path("data").path("kbId").asText();

        FileVO deletedDoc = fileStorageService.storeStream(
                "obsolete.md",
                "d/obsolete.md",
                new ByteArrayInputStream("# 旧正文".getBytes(StandardCharsets.UTF_8)),
                ownerPrincipal);
        FileVO activeDoc = fileStorageService.storeStream(
                "current.md",
                "d/current.md",
                new ByteArrayInputStream("# 新正文".getBytes(StandardCharsets.UTF_8)),
                ownerPrincipal);
        mvc.perform(post("/api/kb/" + kbId + "/files")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileIds\":[\"" + deletedDoc.fileId() + "\",\"" + activeDoc.fileId() + "\"]}"))
                .andExpect(status().isOk());
        dispatcher.dispatchOnce();

        // 关闭 RAG 期间删除文档：写入 PENDING 删除事件
        ragProperties.setEnabled(false);
        try {
            fileStorageService.delete(deletedDoc.fileId(), ownerPrincipal);
            assertFalse(outboxMapper.findPendingRemovalsByKbIds(List.of(kbId), 10).isEmpty());
        } finally {
            ragProperties.setEnabled(true);
        }

        CountDownLatch removeStarted = new CountDownLatch(1);
        CountDownLatch allowRemoveFinish = new CountDownLatch(1);
        AtomicBoolean indexCleaned = new AtomicBoolean(false);
        AtomicBoolean chatEnteredBeforeClean = new AtomicBoolean(false);
        AtomicBoolean failRemove = new AtomicBoolean(true);
        AtomicReference<String> removeQuery = new AtomicReference<>();
        AtomicInteger chatHits = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        HttpServer chatServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        chatServer.setExecutor(pool);
        chatServer.createContext("/internal/events", ex -> {
            ex.getRequestBody().readAllBytes();
            removeQuery.set(ex.getRequestURI().getQuery());
            if (failRemove.get()) {
                ex.sendResponseHeaders(503, -1);
                ex.close();
                return;
            }
            removeStarted.countDown();
            try {
                allowRemoveFinish.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            indexCleaned.set(true);
            byte[] resp = "{\"accepted\":1}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        chatServer.createContext("/internal/chat/stream", ex -> {
            ex.getRequestBody().readAllBytes();
            chatHits.incrementAndGet();
            if (!indexCleaned.get()) {
                chatEnteredBeforeClean.set(true);
            }
            String fileId = indexCleaned.get() ? activeDoc.fileId() : deletedDoc.fileId();
            String fileName = indexCleaned.get() ? "current.md" : "obsolete.md";
            String sse = "event: citations\n"
                    + "data: [{\"index\":1,\"kbId\":\"" + kbId + "\",\"fileId\":\"" + fileId
                    + "\",\"fileName\":\"" + fileName + "\",\"relativePath\":\"d/" + fileName
                    + "\",\"pageNo\":null,\"heading\":\"\",\"snippet\":\"最新正文\",\"score\":0.95,\"retrievalMode\":\"HYBRID\"}]\n\n"
                    + "event: delta\n"
                    + "data: {\"content\":\"基于最新索引的回答 [1]。\"}\n\n"
                    + "event: done\n"
                    + "data: {\"retrievalMode\":\"HYBRID\"}\n\n";
            byte[] resp = sse.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        chatServer.start();

        String prevBaseUrl = ragProperties.getBaseUrl();
        try {
            ragProperties.setBaseUrl("http://127.0.0.1:" + chatServer.getAddress().getPort());

            // 场景 1：定时任务先投递删除事件但 Python 返回 503 -> 保持 PENDING，随后流式问答返回 503 / 50301 拒绝放行
            assertEquals(0, dispatcher.dispatchOnce());
            assertEquals("sync=true", removeQuery.get());
            assertFalse(outboxMapper.findPendingRemovalsByKbIds(List.of(kbId), 10).isEmpty());

            mvc.perform(post("/api/rag/chat/stream")
                            .header("Authorization", "Bearer " + owner.token())
                            .accept(MediaType.TEXT_EVENT_STREAM)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"query\":\"旧正文还在吗\",\"kbIds\":[\"" + kbId + "\"],\"strictMode\":true}"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value(50301));
            assertEquals(0, chatHits.get());

            // 场景 2：定时任务先投递删除事件且 Python 正在清理（尚未完成）-> 此时发起流式问答必须阻塞等待清理完成，绝不先进入 /internal/chat/stream
            failRemove.set(false);
            removeQuery.set(null);
            for (RagOutboxEvent ev : outboxMapper.findPendingRemovalsByKbIds(List.of(kbId), 10)) {
                ev.setNextRetryAt(java.time.LocalDateTime.now().minusSeconds(5));
                outboxMapper.updateById(ev);
            }

            Future<Integer> dispatchFuture = pool.submit(() -> dispatcher.dispatchOnce());
            assertTrue(removeStarted.await(5, TimeUnit.SECONDS));
            assertEquals("sync=true", removeQuery.get());
            assertFalse(outboxMapper.findPendingRemovalsByKbIds(List.of(kbId), 10).isEmpty());

            Future<?> releaseFuture = pool.submit(() -> {
                Thread.sleep(150);
                assertEquals(0, chatHits.get());
                assertFalse(chatEnteredBeforeClean.get());
                allowRemoveFinish.countDown();
                return null;
            });

            MvcResult chatRes = mvc.perform(post("/api/rag/chat/stream")
                            .header("Authorization", "Bearer " + owner.token())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"query\":\"现在能回答了吗\",\"kbIds\":[\"" + kbId + "\"],\"strictMode\":true}"))
                    .andExpect(status().isOk())
                    .andReturn();

            assertEquals(1, dispatchFuture.get(5, TimeUnit.SECONDS));
            releaseFuture.get(5, TimeUnit.SECONDS);
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(chatRes))
                    .andExpect(status().isOk());

            assertFalse(chatEnteredBeforeClean.get());
            assertEquals(1, chatHits.get());
            assertTrue(outboxMapper.findPendingRemovalsByKbIds(List.of(kbId), 10).isEmpty());

            MvcResult sessRes = mvc.perform(get("/api/rag/sessions").header("Authorization", "Bearer " + owner.token()))
                    .andExpect(status().isOk())
                    .andReturn();
            String sessionId = objectMapper.readTree(sessRes.getResponse().getContentAsString())
                    .path("data").get(0).path("sessionId").asText();
            mvc.perform(get("/api/rag/sessions/" + sessionId + "/messages")
                            .header("Authorization", "Bearer " + owner.token()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[1].citations[0].fileName").value("current.md"));
        } finally {
            allowRemoveFinish.countDown();
            ragProperties.setBaseUrl(prevBaseUrl);
            chatServer.stop(0);
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("知识库在线新建文档自动绑定入库，且通过文件库原地编辑后自动触发知识库重索引")
    void kbCreateTextDocumentAndFileEditSyncReindex() throws Exception {
        AuthResponse owner = registerOrLogin("kb_doc_owner");
        AuthResponse viewer = registerOrLogin("kb_doc_viewer");

        MvcResult kbRes = mvc.perform(post("/api/kb")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"在线新建测试库\",\"description\":\"测试在线新建与联动重索引\",\"spaceType\":\"TEAM\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        String kbId = objectMapper.readTree(kbRes.getResponse().getContentAsString())
                .path("data").path("kbId").asText();

        mvc.perform(post("/api/kb/" + kbId + "/members")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new UpsertMemberRequest(viewer.user().username(), "VIEWER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        // 1. VIEWER 无写入权限，禁止新建
        mvc.perform(post("/api/kb/" + kbId + "/files/text")
                        .header("Authorization", "Bearer " + viewer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"blocked.md\",\"dir\":\"\",\"content\":\"nope\"}"))
                .andExpect(status().isForbidden());

        // 2. 空内容拒绝入库（43013），且不产生脏文件
        mvc.perform(post("/api/kb/" + kbId + "/files/text")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"empty.md\",\"dir\":\"\",\"content\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(43013));

        // 3. 不支持的格式拒绝在线新建（43009）
        mvc.perform(post("/api/kb/" + kbId + "/files/text")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"deck.pptx\",\"dir\":\"\",\"content\":\"binary\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(43009));

        // 4. 所有者在知识库内新建文档，自动落盘并绑定入库
        MvcResult createRes = mvc.perform(post("/api/kb/" + kbId + "/files/text")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"wiki.md\",\"dir\":\"kb-notes\",\"content\":\"# 团队规范\\n\\n第一版\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.fileName").value("wiki.md"))
                .andExpect(jsonPath("$.data.relativePath").value("kb-notes/wiki.md"))
                .andReturn();
        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("data");
        String fileId = created.path("fileId").asText();
        String hashV1 = created.path("fileHash").asText();

        mvc.perform(get("/api/kb/" + kbId + "/files")
                        .header("Authorization", "Bearer " + owner.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].fileId").value(fileId))
                .andExpect(jsonPath("$.data[0].textEditable").value(true));

        // 同名默认拒绝覆盖（10009）
        mvc.perform(post("/api/kb/" + kbId + "/files/text")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"wiki.md\",\"dir\":\"kb-notes\",\"content\":\"duplicate\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10009));

        // 5. 通过普通文件库接口原地编辑该文件，知识库绑定哈希同步更新并入队重索引事件
        MvcResult saveRes = mvc.perform(put("/api/file/" + fileId + "/text")
                        .header("Authorization", "Bearer " + owner.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"# 团队规范\\n\\n第二版更新\",\"expectedFileHash\":\"" + hashV1 + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        String hashV2 = objectMapper.readTree(saveRes.getResponse().getContentAsString())
                .path("data").path("fileHash").asText();
        assertNotEquals(hashV1, hashV2);

        KbFileBinding binding = bindingMapper.findByKbAndFile(kbId, fileId);
        assertNotNull(binding);
        assertEquals(hashV2, binding.getFileHash());
        List<RagOutboxEvent> pendingUpserts = outboxMapper.findDuePending(java.time.LocalDateTime.now().plusMinutes(1), 50)
                .stream()
                .filter(e -> kbId.equals(e.getKbId()) && fileId.equals(e.getFileId())
                        && RagOutboxEvent.TYPE_BINDING_UPSERT.equals(e.getEventType())
                        && hashV2.equals(e.getFileHash()))
                .toList();
        assertFalse(pendingUpserts.isEmpty());
    }
}
