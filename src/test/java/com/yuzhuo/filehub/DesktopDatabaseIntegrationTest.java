package com.yuzhuo.filehub;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yuzhuo.filehub.auth.AuthService;
import com.yuzhuo.filehub.auth.DownloadTicketService;
import com.yuzhuo.filehub.auth.UserPrincipal;
import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.common.LockRegistry;
import com.yuzhuo.filehub.config.StorageProperties;
import com.yuzhuo.filehub.dto.AuthResponse;
import com.yuzhuo.filehub.dto.CreateShareRequest;
import com.yuzhuo.filehub.dto.InitUploadRequest;
import com.yuzhuo.filehub.dto.InitUploadResponse;
import com.yuzhuo.filehub.dto.LoginRequest;
import com.yuzhuo.filehub.dto.PageResponse;
import com.yuzhuo.filehub.dto.RegisterRequest;
import com.yuzhuo.filehub.dto.ShareCreatedResponse;
import com.yuzhuo.filehub.dto.ShareMetaResponse;
import com.yuzhuo.filehub.dto.ShareVerifyResponse;
import com.yuzhuo.filehub.entity.DownloadTicket;
import com.yuzhuo.filehub.entity.FileInfo;
import com.yuzhuo.filehub.entity.FileShare;
import com.yuzhuo.filehub.mapper.DownloadTicketMapper;
import com.yuzhuo.filehub.mapper.FileChunkMapper;
import com.yuzhuo.filehub.mapper.FileInfoMapper;
import com.yuzhuo.filehub.mapper.FileShareMapper;
import com.yuzhuo.filehub.mapper.UserAccountMapper;
import com.yuzhuo.filehub.service.FileStorageService;
import com.yuzhuo.filehub.service.FolderService;
import com.yuzhuo.filehub.service.QuotaService;
import com.yuzhuo.filehub.service.ShareService;
import com.yuzhuo.filehub.storage.LocalDiskStorage;
import com.yuzhuo.filehub.storage.StorageBackend;
import com.yuzhuo.filehub.util.HashUtil;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 桌面版真实数据库冒烟：不起 MySQL，用 H2 文件库把「注册 → 分片 → 合并 →
 * 搜索 → 下载 → 清理」整条链路跑一遍。
 *
 * <p>重点覆盖 MySQL 方言修补：DATE_SUB 改成传入 cutoff、分片 upsert、
 * 分页方言自动识别、全文搜索回退 LIKE、用户名大小写不敏感。</p>
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "server.port=0",
                "file-hub.cleanup-initial-delay-ms=3600000",
                "file-hub.rate-limit.enabled=false"
        })
@ActiveProfiles("desktop")
@AutoConfigureMockMvc
class DesktopDatabaseIntegrationTest {

    private static final Path DATA_DIR;

    static {
        try {
            DATA_DIR = Files.createTempDirectory("filehub-desktop-test-");
            System.setProperty("filehub.data.dir",
                    DATA_DIR.toString().replace('\\', '/'));
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Autowired
    AuthService authService;

    @Autowired
    FileStorageService service;

    @Autowired
    FileInfoMapper fileInfoMapper;

    @Autowired
    ShareService shareService;

    @Autowired
    DownloadTicketService ticketService;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    MockMvc mockMvc;

    @Autowired
    UserAccountMapper userAccountMapper;

    @Autowired
    QuotaService quotaService;

    @Autowired
    FileShareMapper fileShareMapper;

    @Autowired
    DownloadTicketMapper downloadTicketMapper;

    @Autowired
    FolderService folderService;

    @Autowired
    FileChunkMapper fileChunkMapper;

    @Autowired
    LocalDiskStorage localDiskStorage;

    @Autowired
    StorageProperties storageProperties;

    @Autowired
    LockRegistry lockRegistry;

    @Autowired
    MeterRegistry meterRegistry;

    @Test
    @DisplayName("桌面 H2：注册/大小写登录/分片重传/合并/搜索/下载/清理")
    void fullDesktopFlow() throws Exception {
        // 1. 第一个注册用户是管理员；用户名大小写不敏感（MySQL 默认 collation 的语义）
        AuthResponse registered = authService.register(new RegisterRequest("Alice", "filehub-test-pass"));
        assertEquals("ADMIN", registered.user().role());
        assertTrue(Files.exists(DATA_DIR.resolve("db/filehub.mv.db")), "H2 数据文件应已创建");

        AuthResponse loggedIn = authService.login(new LoginRequest("alice", "filehub-test-pass"));
        UserPrincipal user = new UserPrincipal(
                loggedIn.user().id(), loggedIn.user().username(), loggedIn.user().role());

        // 2. 上传：分片重复提交两次，验证 H2 的 ON DUPLICATE KEY UPDATE
        byte[] content = "file-hub desktop 桌面版 测试内容".getBytes(StandardCharsets.UTF_8);
        String fileHash = HashUtil.sha256Hex(content);
        InitUploadResponse init = service.init(
                new InitUploadRequest("桌面测试.txt", (long) content.length, fileHash), user);
        String fileId = init.fileId();
        String chunkHash = HashUtil.sha256Hex(content);

        service.saveChunk(fileId, 0, new ByteArrayInputStream(content), chunkHash, user);
        service.saveChunk(fileId, 0, new ByteArrayInputStream(content), chunkHash, user);
        service.complete(fileId, user);

        FileInfo done = service.requireInfo(fileId, user);
        assertEquals(FileInfo.STATUS_DONE, done.getStatus());
        assertEquals(fileHash, done.getFileHash());

        // 3. 关键词搜索走 LIKE 回退（desktop profile 关闭了 fulltext），大小写不敏感且转义通配符
        PageResponse<?> page = service.list(1, 10, "桌面", null, "time_desc", user, null);
        assertEquals(1, page.total());
        assertEquals(1, service.list(1, 10, "桌面测试.TXT", null, "time_desc", user, null).total());
        assertEquals(0, service.list(1, 10, "桌面_试", null, "time_desc", user, null).total());
        assertEquals(0, service.list(1, 10, "桌面%试", null, "time_desc", user, null).total());

        // 4. 下载内容与原始字节一致
        try (InputStream in = service.openForRead(done)) {
            assertTrue(java.util.Arrays.equals(content, in.readAllBytes()));
        }

        // 5. 清理过期上传任务：DATE_SUB 改成 Java cutoff 后仍需在 H2 上工作
        InitUploadResponse stale = service.init(
                new InitUploadRequest("stale.bin", 12L, "a".repeat(64)), user);
        jdbcTemplate.update("UPDATE file_info SET update_time = ? WHERE file_id = ?",
                LocalDateTime.now().minusDays(2), stale.fileId());
        service.cleanupExpiredUploads();

        FileInfo removed = fileInfoMapper.selectOne(new LambdaQueryWrapper<FileInfo>()
                .eq(FileInfo::getFileId, stale.fileId()));
        assertNull(removed, "过期上传任务应被删除");

        assertNotNull(done.getStoragePath());

        assertFolderUploadFlow(user, loggedIn.token());
    }

    private void assertFolderUploadFlow(UserPrincipal user, String token) throws Exception {
        byte[] content = "folder upload 同内容不同目录".getBytes(StandardCharsets.UTF_8);
        String hash = HashUtil.sha256Hex(content);
        String longPath = "资料/" + "子目录/".repeat(80) + "same.txt";
        var firstRequest = new InitUploadRequest("same.txt", (long) content.length, hash, longPath);
        var first = service.init(firstRequest, user);
        var other = service.init(new InitUploadRequest("same.txt", (long) content.length, hash,
                "资料/other/same.txt"), user);

        assertFalse(first.instant());
        assertFalse(other.instant());
        assertNotEquals(first.fileId(), other.fileId(), "同内容不同目录必须保留独立逻辑记录");
        assertEquals(first.fileId(), service.init(firstRequest, user).fileId(), "相同路径重新选择可续传");
        assertEquals(longPath, service.requireInfo(first.fileId(), user).getRelativePath());

        service.saveChunk(first.fileId(), 0, new ByteArrayInputStream(content), hash, user);
        var completed = service.complete(first.fileId(), user);
        assertEquals(longPath, completed.relativePath());
        assertEquals("same.txt", completed.fileName());

        var instant = service.init(new InitUploadRequest("same.txt", (long) content.length, hash,
                "资料/third/same.txt"), user);
        assertTrue(instant.instant());
        assertNotEquals(first.fileId(), instant.fileId());
        var instantInfo = service.requireInfo(instant.fileId(), user);
        assertEquals("资料/third/same.txt", instantInfo.getRelativePath());
        assertEquals(service.requireInfo(first.fileId(), user).getStoragePath(), instantInfo.getStoragePath());
        var listed = service.list(1, 100, "same.txt", null, "time_desc", user, null).items();
        assertTrue(listed.stream().anyMatch(f -> f.fileId().equals(first.fileId())
                && longPath.equals(f.relativePath())));

        // 下载仍保留叶子文件名，目录元数据不会改变磁盘路径或下载名称。
        mockMvc.perform(get("/api/file/" + first.fileId() + "/download")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(result -> assertTrue(result.getResponse().getHeader("Content-Disposition")
                        .contains("filename*=UTF-8''same.txt")));

        // HTTP 反序列化允许不传 relativePath，旧客户端仍可上传普通文件。
        mockMvc.perform(post("/api/file/init")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"ordinary.txt\",\"fileSize\":" + content.length
                                + ",\"fileHash\":\"" + hash + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(post("/api/file/init")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"same.txt\",\"fileSize\":" + content.length
                                + ",\"fileHash\":\"" + hash + "\",\"relativePath\":\"../same.txt\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));

        var empty = service.init(new InitUploadRequest("empty.txt", 0L,
                HashUtil.sha256Hex(new byte[0]), "资料/empty.txt"), user);
        assertEquals("资料/empty.txt", service.complete(empty.fileId(), user).relativePath());
        service.delete(other.fileId(), user);
    }

    @Test
    @DisplayName("桌面 H2：分享创建/校验/票据下载/锁定/重置/取消")
    void shareFlow() throws Exception {
        AuthResponse registered = authService.register(
                new RegisterRequest("ShareUser", "filehub-share-pass"));
        UserPrincipal user = new UserPrincipal(
                registered.user().id(), registered.user().username(), registered.user().role());

        byte[] content = "share 分享测试内容".getBytes(StandardCharsets.UTF_8);
        String fileHash = HashUtil.sha256Hex(content);
        InitUploadResponse init = service.init(
                new InitUploadRequest("分享测试.bin", (long) content.length, fileHash), user);
        service.saveChunk(init.fileId(), 0, new ByteArrayInputStream(content),
                HashUtil.sha256Hex(content), user);
        service.complete(init.fileId(), user);

        ShareCreatedResponse created = shareService.create(
                new CreateShareRequest(init.fileId(), 7), user);
        assertEquals(4, created.code().length());
        assertNotNull(created.expiresAt());

        ShareMetaResponse meta = shareService.meta(created.token());
        assertEquals(ShareService.STATE_ACTIVE, meta.state());

        String wrong = "AAAA".equals(created.code()) ? "BBBB" : "AAAA";
        BizException wrongEx = assertThrows(BizException.class,
                () -> shareService.verify(created.token(), wrong));
        assertEquals(42003, wrongEx.getCode());

        // 提取码大小写归一后应通过；票据兑换回创建者身份
        ShareVerifyResponse ok = shareService.verify(created.token(), created.code().toLowerCase());
        assertEquals("分享测试.bin", ok.fileName());
        assertTrue(ok.downloadUrl().contains(
                "/api/file/" + init.fileId() + "/download?ticket="));
        String ticket = ok.downloadUrl().substring(
                ok.downloadUrl().indexOf("ticket=") + "ticket=".length());
        assertNotNull(ticketService.resolve(init.fileId(), ticket));
        try (InputStream in = service.openForRead(service.requireInfo(init.fileId(), user))) {
            assertArrayEquals(content, in.readAllBytes());
        }

        shareService.cancel(created.token(), user);
        assertEquals(42001, assertThrows(BizException.class,
                () -> shareService.meta(created.token())).getCode());

        // 永久分享：连续错 10 次锁定，重置提取码后立即恢复
        ShareCreatedResponse permanent = shareService.create(
                new CreateShareRequest(init.fileId(), 0), user);
        assertNull(permanent.expiresAt());
        String wrong2 = "AAAA".equals(permanent.code()) ? "BBBB" : "AAAA";
        for (int i = 0; i < 9; i++) {
            BizException ex = assertThrows(BizException.class,
                    () -> shareService.verify(permanent.token(), wrong2));
            assertEquals(42003, ex.getCode());
        }
        assertEquals(42004, assertThrows(BizException.class,
                () -> shareService.verify(permanent.token(), wrong2)).getCode());
        assertEquals(42004, assertThrows(BizException.class,
                () -> shareService.verify(permanent.token(), permanent.code())).getCode());

        var reset = shareService.resetCode(permanent.token(), user);
        assertEquals(4, reset.code().length());
        ShareVerifyResponse afterReset = shareService.verify(permanent.token(), reset.code());
        assertEquals(init.fileId(), afterReset.fileId());
    }

    @Test
    @DisplayName("桌面 H2：同账号并发上传严格串行预留配额，且撤销后滞后写入的旧版本票据立即失效")
    void concurrentQuotaAndVersionedTicketRevocation() throws Exception {
        AuthResponse registered = authService.register(
                new RegisterRequest("QuotaRace", "filehub-quota-pass"));
        UserPrincipal user = new UserPrincipal(
                registered.user().id(), registered.user().username(), registered.user().role());
        userAccountMapper.updateQuota(user.id(), 15L, LocalDateTime.now());

        byte[] contentA = "0123456789".getBytes(StandardCharsets.UTF_8);
        byte[] contentB = "abcdefghij".getBytes(StandardCharsets.UTF_8);
        String hashA = HashUtil.sha256Hex(contentA);
        String hashB = HashUtil.sha256Hex(contentB);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                try {
                    service.init(new InitUploadRequest("a.bin", 10L, hashA), user);
                    return 0;
                } catch (BizException e) {
                    return e.getCode();
                }
            }));
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                try {
                    service.init(new InitUploadRequest("b.bin", 10L, hashB), user);
                    return 0;
                } catch (BizException e) {
                    return e.getCode();
                }
            }));
            ready.await();
            start.countDown();

            int okCount = 0;
            int rejectedCount = 0;
            for (Future<Integer> f : futures) {
                int code = f.get();
                if (code == 0) {
                    okCount++;
                } else if (code == 41001) {
                    rejectedCount++;
                }
            }
            assertEquals(1, okCount, "配额 15 字节下并发两个 10 字节上传只能放行 1 个");
            assertEquals(1, rejectedCount, "第二个并发上传必须被 41001 拦截");
            assertTrue(quotaService.usedBytesFor(user.id()) <= 15L);
        } finally {
            pool.shutdownNow();
        }

        // 验证「撤销发生在计数与票据写入之间」：直接落库一张旧版票据，resetCode/cancel 后即使未删行也不能兑换
        userAccountMapper.updateQuota(user.id(), -1L, LocalDateTime.now());
        InitUploadResponse uploaded = service.init(
                new InitUploadRequest("ver.bin", 10L, hashA), user);
        service.saveChunk(uploaded.fileId(), 0, new ByteArrayInputStream(contentA), hashA, user);
        service.complete(uploaded.fileId(), user);

        ShareCreatedResponse shareResp = shareService.create(
                new CreateShareRequest(uploaded.fileId(), 7), user);
        FileShare shareRow = fileShareMapper.findByToken(shareResp.token());
        int v0 = DownloadTicketService.versionOf(shareRow.getAuthVersion());

        // 模拟撤销先发生（推进 auth_version），并发线程稍后才把旧版本票据插入 DB
        shareService.resetCode(shareResp.token(), user);
        String lateRawTicket = ticketService.issue(
                uploaded.fileId(), user, shareRow.getId(), v0).ticket();

        assertNull(ticketService.resolve(uploaded.fileId(), lateRawTicket));
        assertNull(ticketService.resolveForShare(uploaded.fileId(), shareRow.getId(), lateRawTicket));
        assertTrue(downloadTicketMapper.deleteByShareId(shareRow.getId()) >= 0);
    }

    @Test
    @DisplayName("桌面 H2：流式覆盖上传期间旧文件被并发删除并占满配额时，新覆盖必须被拒绝且不超配额")
    void streamOverwriteDoesNotExceedQuotaWhenOldFileConcurrentlyReplaced() throws Exception {
        AuthResponse registered = authService.register(
                new RegisterRequest("StreamQuotaRace", "filehub-stream-pass"));
        UserPrincipal user = new UserPrincipal(
                registered.user().id(), registered.user().username(), registered.user().role());
        userAccountMapper.updateQuota(user.id(), 15L, LocalDateTime.now());

        // 1. 先写入 10 字节 a.txt（剩余配额 5 字节）
        byte[] tenA = "aaaaaaaaaa".getBytes(StandardCharsets.UTF_8);
        var oldA = service.storeStream("a.txt", "", new ByteArrayInputStream(tenA), user);
        assertEquals(10L, quotaService.usedBytesFor(user.id()));

        // 2. 启动流式覆盖 a.txt（10 字节），读完前 5 字节后暂停在流读取阶段
        CountDownLatch midStreamReady = new CountDownLatch(1);
        CountDownLatch allowStreamFinish = new CountDownLatch(1);
        InputStream slowOverwriteStream = new InputStream() {
            private final byte[] data = "0123456789".getBytes(StandardCharsets.UTF_8);
            private int pos = 0;

            @Override
            public int read() throws IOException {
                byte[] b = new byte[1];
                int n = read(b, 0, 1);
                return n <= 0 ? -1 : (b[0] & 0xFF);
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (pos >= data.length) {
                    return -1;
                }
                if (pos == 0) {
                    int n = Math.min(5, len);
                    System.arraycopy(data, 0, b, off, n);
                    pos += n;
                    return n;
                }
                midStreamReady.countDown();
                try {
                    assertTrue(allowStreamFinish.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                int n = Math.min(data.length - pos, len);
                System.arraycopy(data, pos, b, off, n);
                pos += n;
                return n;
            }
        };

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> overwriteFuture = pool.submit(() ->
                    service.storeStream("a.txt", "", slowOverwriteStream, user));
            assertTrue(midStreamReady.await(10, TimeUnit.SECONDS));

            // 3. 并发删除旧 a.txt，并上传 10 字节 b.txt（此时已用 10 / 15）
            service.delete(oldA.fileId(), user);
            byte[] tenB = "bbbbbbbbbb".getBytes(StandardCharsets.UTF_8);
            var bVo = service.storeStream("b.txt", "", new ByteArrayInputStream(tenB), user);
            assertEquals(10L, quotaService.usedBytesFor(user.id()));

            // 4. 放行慢流：由于旧 a.txt 已不存在、当前已用 10 字节，10 字节覆盖将超过 15 字节配额，必须被 41001 拒绝
            allowStreamFinish.countDown();
            ExecutionException execEx = assertThrows(ExecutionException.class, overwriteFuture::get);
            assertTrue(execEx.getCause() instanceof BizException);
            assertEquals(41001, ((BizException) execEx.getCause()).getCode());
            assertEquals(10L, quotaService.usedBytesFor(user.id()));

            // 5. 合法场景：再写 5 字节 c.txt（15/15），同路径覆盖 b.txt（10->10）应成功；若覆盖成 12 字节则失败且原 b.txt 保留
            service.storeStream("c.txt", "", new ByteArrayInputStream("ccccc".getBytes(StandardCharsets.UTF_8)), user);
            assertEquals(15L, quotaService.usedBytesFor(user.id()));

            var replacedB = service.storeStream("b.txt", "",
                    new ByteArrayInputStream("BBBBBBBBBB".getBytes(StandardCharsets.UTF_8)), user);
            assertEquals(15L, quotaService.usedBytesFor(user.id()));

            BizException overEx = assertThrows(BizException.class, () -> service.storeStream(
                    "b.txt", "", new ByteArrayInputStream("123456789012".getBytes(StandardCharsets.UTF_8)), user));
            assertEquals(41001, overEx.getCode());
            assertEquals(15L, quotaService.usedBytesFor(user.id()));
            assertEquals(FileInfo.STATUS_DONE, service.requireInfo(replacedB.fileId(), user).getStatus());
            assertNotNull(bVo);
        } finally {
            allowStreamFinish.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("桌面 H2：条件删除按完整字节精确比较文件名与路径，并发仅大小写改名不会被误删")
    void deleteDoneByIdAndPathComparesBytesAndProtectsRenamedFile() throws Exception {
        AuthResponse registered = authService.register(
                new RegisterRequest("CaseDeleteRace", "filehub-case-pass"));
        UserPrincipal user = new UserPrincipal(
                registered.user().id(), registered.user().username(), registered.user().role());
        userAccountMapper.updateQuota(user.id(), 15L, LocalDateTime.now());

        // 1. 验证按完整字节比较：大小写不同、以及第 1 个字符相同但后续字节不同的长文件名都不得命中
        String longName = "report_prefix_A.txt";
        String longRel = "Docs/" + longName;
        var longVo = service.storeStream(longName, longRel,
                new ByteArrayInputStream("12345".getBytes(StandardCharsets.UTF_8)), user);
        FileInfo longRow = service.requireInfo(longVo.fileId(), user);

        assertEquals(0, fileInfoMapper.deleteDoneByIdAndPath(
                longRow.getId(), user.id(), "Report_prefix_A.txt", "Docs/Report_prefix_A.txt"));
        assertEquals(0, fileInfoMapper.deleteDoneByIdAndPath(
                longRow.getId(), user.id(), longName, "docs/" + longName));
        assertEquals(0, fileInfoMapper.deleteDoneByIdAndPath(
                longRow.getId(), user.id(), "report_prefix_B.txt", longRel));
        assertEquals(1, fileInfoMapper.deleteDoneByIdAndPath(
                longRow.getId(), user.id(), longName, longRel));

        // 2. 并发改名场景：上传 10 字节 Docs/Report.txt，流式覆盖 Docs/Report.txt 过程中被并发改名为 Docs/report.txt
        var origVo = service.storeStream("Report.txt", "Docs/Report.txt",
                new ByteArrayInputStream("0123456789".getBytes(StandardCharsets.UTF_8)), user);
        assertEquals(10L, quotaService.usedBytesFor(user.id()));

        CountDownLatch midStreamReady = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        InputStream slowStream = new InputStream() {
            private final byte[] data = "abcdefghij".getBytes(StandardCharsets.UTF_8);
            private int pos = 0;

            @Override
            public int read() throws IOException {
                byte[] b = new byte[1];
                int n = read(b, 0, 1);
                return n <= 0 ? -1 : (b[0] & 0xFF);
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (pos >= data.length) {
                    return -1;
                }
                if (pos == 0) {
                    int n = Math.min(5, len);
                    System.arraycopy(data, 0, b, off, n);
                    pos += n;
                    return n;
                }
                midStreamReady.countDown();
                try {
                    assertTrue(allowFinish.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                int n = Math.min(data.length - pos, len);
                System.arraycopy(data, pos, b, off, n);
                pos += n;
                return n;
            }
        };

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> overwriteFuture = pool.submit(() ->
                    service.storeStream("Report.txt", "Docs/Report.txt", slowStream, user));
            assertTrue(midStreamReady.await(10, TimeUnit.SECONDS));

            // 另一请求将 Docs/Report.txt 改名为 Docs/report.txt
            folderService.moveFile(origVo.fileId(), "Docs", "report.txt", user);
            allowFinish.countDown();

            // 原先查到的 Docs/Report.txt 现已改名为 Docs/report.txt：条件删除不能误删 report.txt，
            // 且在 15 字节配额下新上传 10 字节 Docs/Report.txt 被 41001 拒绝，Docs/report.txt 完好保留。
            ExecutionException execEx = assertThrows(ExecutionException.class, overwriteFuture::get);
            assertTrue(execEx.getCause() instanceof BizException);
            assertEquals(41001, ((BizException) execEx.getCause()).getCode());

            FileInfo preserved = service.requireInfo(origVo.fileId(), user);
            assertEquals("report.txt", preserved.getFileName());
            assertEquals("Docs/report.txt", preserved.getRelativePath());
            assertEquals(10L, quotaService.usedBytesFor(user.id()));
        } finally {
            allowFinish.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("桌面 H2：对象已写入存储但配额事务尚未开始期间发生删旧占满或仅大小写改名时，仍保证配额与物理清理正确")
    void streamOverwriteHandlesRaceAfterObjectPutBeforeQuotaTransaction() throws Exception {
        AuthResponse registered = authService.register(
                new RegisterRequest("PostPutRace", "filehub-postput-pass"));
        UserPrincipal user = new UserPrincipal(
                registered.user().id(), registered.user().username(), registered.user().role());
        userAccountMapper.updateQuota(user.id(), 15L, LocalDateTime.now());

        AtomicReference<CountDownLatch> putStarted = new AtomicReference<>();
        AtomicReference<CountDownLatch> allowQuotaTx = new AtomicReference<>();
        AtomicReference<String> writtenPath = new AtomicReference<>();

        StorageBackend hookedBackend = new StorageBackend() {
            @Override
            public void put(String relativePath, Path source) throws IOException {
                localDiskStorage.put(relativePath, source);
                writtenPath.set(relativePath);
                CountDownLatch started = putStarted.get();
                if (started != null) {
                    started.countDown();
                }
                CountDownLatch allow = allowQuotaTx.get();
                if (allow != null) {
                    try {
                        if (!allow.await(10, TimeUnit.SECONDS)) {
                            throw new IOException("Timed out waiting to enter quota transaction");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                }
            }

            @Override
            public InputStream open(String relativePath) throws IOException {
                return localDiskStorage.open(relativePath);
            }

            @Override
            public InputStream openRange(String relativePath, long offset, long length) throws IOException {
                return localDiskStorage.openRange(relativePath, offset, length);
            }

            @Override
            public boolean exists(String relativePath) {
                return localDiskStorage.exists(relativePath);
            }

            @Override
            public long size(String relativePath) {
                return localDiskStorage.size(relativePath);
            }

            @Override
            public boolean delete(String relativePath) {
                return localDiskStorage.delete(relativePath);
            }

            @Override
            public List<String> listFilePaths() {
                return localDiskStorage.listFilePaths();
            }

            @Override
            public boolean fileOlderThan(String relativePath, Duration age) {
                return localDiskStorage.fileOlderThan(relativePath, age);
            }

            @Override
            public String backendName() {
                return localDiskStorage.backendName();
            }
        };

        FileStorageService hookedService = new FileStorageService(
                fileInfoMapper, fileChunkMapper, localDiskStorage, hookedBackend,
                storageProperties, lockRegistry, meterRegistry);
        hookedService.setQuotaService(quotaService);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // 场景 1：对象已 put 落盘、配额事务尚未开始期间，并发删旧 a.txt 并上传 b.txt
            var oldA = service.storeStream("a.txt", "",
                    new ByteArrayInputStream("aaaaaaaaaa".getBytes(StandardCharsets.UTF_8)), user);
            assertEquals(10L, quotaService.usedBytesFor(user.id()));

            CountDownLatch started1 = new CountDownLatch(1);
            CountDownLatch allow1 = new CountDownLatch(1);
            putStarted.set(started1);
            allowQuotaTx.set(allow1);
            writtenPath.set(null);

            Future<?> future1 = pool.submit(() -> hookedService.storeStream(
                    "a.txt", "", new ByteArrayInputStream("1111111111".getBytes(StandardCharsets.UTF_8)), user));
            assertTrue(started1.await(10, TimeUnit.SECONDS));

            String path1 = writtenPath.get();
            assertNotNull(path1);
            assertTrue(localDiskStorage.exists(path1), "物理对象应已写入存储，但配额事务尚未开始");

            service.delete(oldA.fileId(), user);
            var bVo = service.storeStream("b.txt", "",
                    new ByteArrayInputStream("bbbbbbbbbb".getBytes(StandardCharsets.UTF_8)), user);
            assertEquals(10L, quotaService.usedBytesFor(user.id()));

            allow1.countDown();
            ExecutionException ex1 = assertThrows(ExecutionException.class, future1::get);
            assertTrue(ex1.getCause() instanceof BizException);
            assertEquals(41001, ((BizException) ex1.getCause()).getCode());
            assertEquals(10L, quotaService.usedBytesFor(user.id()));
            assertFalse(localDiskStorage.exists(path1), "事务失败后刚写入的孤儿物理对象必须已被清理");

            // 场景 2：对象已 put 落盘、配额事务尚未开始期间，Docs/Report.txt 被并发改名为 Docs/report.txt
            service.delete(bVo.fileId(), user);
            var reportVo = service.storeStream("Report.txt", "Docs/Report.txt",
                    new ByteArrayInputStream("2222222222".getBytes(StandardCharsets.UTF_8)), user);
            assertEquals(10L, quotaService.usedBytesFor(user.id()));

            CountDownLatch started2 = new CountDownLatch(1);
            CountDownLatch allow2 = new CountDownLatch(1);
            putStarted.set(started2);
            allowQuotaTx.set(allow2);
            writtenPath.set(null);

            Future<?> future2 = pool.submit(() -> hookedService.storeStream(
                    "Report.txt", "Docs/Report.txt",
                    new ByteArrayInputStream("3333333333".getBytes(StandardCharsets.UTF_8)), user));
            assertTrue(started2.await(10, TimeUnit.SECONDS));

            String path2 = writtenPath.get();
            assertNotNull(path2);
            assertTrue(localDiskStorage.exists(path2));

            folderService.moveFile(reportVo.fileId(), "Docs", "report.txt", user);
            allow2.countDown();

            ExecutionException ex2 = assertThrows(ExecutionException.class, future2::get);
            assertTrue(ex2.getCause() instanceof BizException);
            assertEquals(41001, ((BizException) ex2.getCause()).getCode());
            assertFalse(localDiskStorage.exists(path2));

            FileInfo preserved = service.requireInfo(reportVo.fileId(), user);
            assertEquals("report.txt", preserved.getFileName());
            assertEquals("Docs/report.txt", preserved.getRelativePath());
            assertEquals(FileInfo.STATUS_DONE, preserved.getStatus());
            assertEquals(10L, quotaService.usedBytesFor(user.id()));
        } finally {
            CountDownLatch cur = allowQuotaTx.get();
            if (cur != null) {
                cur.countDown();
            }
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("匿名分享接口放行，管理接口仍需登录")
    void shareSecurity() throws Exception {
        String token = "AAAABBBBCCCCDDDDEEEEFFFF";

        mockMvc.perform(get("/api/public/share/" + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(42001));

        mockMvc.perform(post("/api/public/share/" + token + "/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"ABCD\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(42001));

        mockMvc.perform(get("/api/share/mine"))
                .andExpect(status().isUnauthorized());
    }

    @AfterAll
    static void cleanup() {
        try (var paths = Files.walk(DATA_DIR)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // Windows 上 H2 已关闭仍可能短暂占用文件，留给临时目录清理
                }
            });
        } catch (IOException ignored) {
            // best effort
        }
    }
}
