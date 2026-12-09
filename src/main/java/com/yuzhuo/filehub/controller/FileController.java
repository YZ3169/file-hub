package com.yuzhuo.filehub.controller;

import com.yuzhuo.filehub.auth.AuthException;
import com.yuzhuo.filehub.auth.DownloadTicketService;
import com.yuzhuo.filehub.auth.UserPrincipal;
import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.common.Result;
import com.yuzhuo.filehub.config.StorageProperties;
import com.yuzhuo.filehub.config.ShareProperties;
import com.yuzhuo.filehub.dto.CheckResponse;
import com.yuzhuo.filehub.dto.CreateTextFileRequest;
import com.yuzhuo.filehub.dto.DownloadTicketResponse;
import com.yuzhuo.filehub.dto.FileVO;
import com.yuzhuo.filehub.dto.InitUploadRequest;
import com.yuzhuo.filehub.dto.InitUploadResponse;
import com.yuzhuo.filehub.dto.PageResponse;
import com.yuzhuo.filehub.dto.SaveTextFileRequest;
import com.yuzhuo.filehub.dto.StatsResponse;
import com.yuzhuo.filehub.dto.UploadStatusResponse;
import com.yuzhuo.filehub.entity.FileInfo;
import com.yuzhuo.filehub.rag.RagProperties;
import com.yuzhuo.filehub.service.AuditService;
import com.yuzhuo.filehub.service.FileStorageService;
import com.yuzhuo.filehub.storage.StorageBackend;
import com.yuzhuo.filehub.util.FileMediaTypeResolver;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/file")
@RequiredArgsConstructor
@Tag(name = "文件", description = "初始化 / 分片 / 合并 / 列表 / 下载 / 删除")
public class FileController {

    private final FileStorageService service;
    private final StorageBackend storageBackend;
    private final StorageProperties props;
    private final ShareProperties shareProperties;
    private final DownloadTicketService ticketService;
    private AuditService auditService;
    private RagProperties ragProperties;
    private FileStreamResponder streamResponder = new FileStreamResponder();

    @Autowired(required = false)
    public void setAuditService(AuditService auditService) {
        this.auditService = auditService;
    }

    @Autowired(required = false)
    public void setRagProperties(RagProperties ragProperties) {
        this.ragProperties = ragProperties;
    }

    @Autowired(required = false)
    public void setStreamResponder(FileStreamResponder streamResponder) {
        if (streamResponder != null) {
            this.streamResponder = streamResponder;
        }
    }

    /** desktop profile 下为 true；前端据此显示桌面版提示，不写死端口 */
    @Value("${file-hub.desktop:false}")
    private boolean desktop;

    /** 前端启动时读一次，拿到分片大小、存储后端标识及 RAG / 在线编辑开关 */
    @GetMapping("/config")
    public Result<Map<String, Object>> config() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chunkSize", props.getChunkSize());
        body.put("backend", storageBackend.backendName());
        body.put("desktop", desktop);
        body.put("shareRequireAuth", shareProperties.isRequireAuth());
        body.put("maxTextEditBytes", props.getMaxTextEditBytes());
        body.put("textEditableExtensions", FileMediaTypeResolver.textEditableExtensions());
        body.put("ragEnabled", ragProperties != null && ragProperties.isEnabled());
        body.put("ragMaxIndexFileBytes", ragProperties != null ? ragProperties.getMaxIndexFileBytes() : 52428800L);
        body.put("ragAllowedExtensions", ragProperties != null ? ragProperties.getAllowedExtensions() : List.of());
        return Result.ok(body);
    }

    /** 在线新建文本文档并直接保存到目标目录 */
    @PostMapping("/text")
    public Result<FileVO> createText(@RequestBody @Valid CreateTextFileRequest req,
                                     @AuthenticationPrincipal UserPrincipal user,
                                     HttpServletRequest request) {
        FileVO vo = service.createTextFile(
                req.fileName(), req.dir(), req.content(), Boolean.TRUE.equals(req.overwrite()), user);
        audit(user, "CREATE_TEXT", "FILE", vo.fileId(),
                vo.relativePath() == null || vo.relativePath().isEmpty() ? vo.fileName() : vo.relativePath(),
                request);
        return Result.ok(vo);
    }

    /** 在线原地编辑并保存已有文本文档（若已绑定知识库将自动触发重索引） */
    @PutMapping("/{fileId}/text")
    public Result<FileVO> saveText(@PathVariable("fileId") String fileId,
                                   @RequestBody @Valid SaveTextFileRequest req,
                                   @AuthenticationPrincipal UserPrincipal user,
                                   HttpServletRequest request) {
        FileVO vo = service.saveTextFile(fileId, req.content(), req.expectedFileHash(), user);
        audit(user, "EDIT_TEXT", "FILE", fileId, vo.fileName(), request);
        return Result.ok(vo);
    }

    /** 秒传预检 */
    @GetMapping("/check")
    public Result<CheckResponse> check(@RequestParam("hash") String hash,
                                       @RequestParam("size") long size,
                                       @AuthenticationPrincipal UserPrincipal user) {
        return Result.ok(service.check(hash, size, user));
    }

    /** 初始化上传，拿 fileId + 需要补传的分片序号 */
    @PostMapping("/init")
    public Result<InitUploadResponse> init(@RequestBody @Valid InitUploadRequest req,
                                           @AuthenticationPrincipal UserPrincipal user) {
        return Result.ok(service.init(req, user));
    }

    /**
     * 上传一个分片。
     *
     * @param chunkHash 可选，分片内容的 SHA-256。带上它，服务端就能在落盘时拦下
     *                  传输损坏的那一片，让客户端只重传这一片，而不是整文件重来。
     */
    @PostMapping("/chunk")
    public Result<Void> uploadChunk(@RequestParam("fileId") String fileId,
                                    @RequestParam("index") int index,
                                    @RequestParam(value = "chunkHash", required = false) String chunkHash,
                                    @RequestPart("chunk") MultipartFile chunk,
                                    @AuthenticationPrincipal UserPrincipal user) throws IOException {
        long maxChunkUpload = props.getChunkSize() + 1024L * 1024L;
        if (chunk.getSize() > maxChunkUpload) {
            throw new BizException(20001, "分片超过大小上限，请检查 chunkSize 配置");
        }
        try (InputStream in = chunk.getInputStream()) {
            service.saveChunk(fileId, index, in, chunkHash, user);
        }
        return Result.ok();
    }

    /** 合并分片 */
    @PostMapping("/{fileId}/complete")
    public Result<FileVO> complete(@PathVariable("fileId") String fileId,
                                   @AuthenticationPrincipal UserPrincipal user,
                                   HttpServletRequest request) {
        FileVO vo = service.complete(fileId, user);
        audit(user, "UPLOAD_DONE", "FILE", vo.fileId(), vo.fileName(), request);
        return Result.ok(vo);
    }

    /** 上传任务状态：以磁盘为准的已传分片，断点续传/坏片补传前先对齐一次 */
    @GetMapping("/{fileId}/status")
    public Result<UploadStatusResponse> status(@PathVariable("fileId") String fileId,
                                               @AuthenticationPrincipal UserPrincipal user) {
        return Result.ok(service.status(fileId, user));
    }

    /**
     * 分页文件列表。
     *
     * @param page    页码，从 1 开始（服务端会夹到 ≥ 1）
     * @param size    每页条数，1–100（服务端会夹紧）
     * @param keyword 可选，按文件名 / SHA-256 / fileId 模糊匹配
     * @param status  可选，0=上传中 1=已完成
     * @param sort    time_desc（默认）/ time_asc / size_desc / size_asc / name_asc
     */
    @GetMapping("/list")
    public Result<PageResponse<FileVO>> list(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "category", required = false) String category,
            @RequestParam(value = "sort", defaultValue = "time_desc") String sort,
            @RequestParam(value = "scope", required = false) String scope,
            @AuthenticationPrincipal UserPrincipal user) {
        return Result.ok(service.list(page, size, keyword, status, category, sort, user, scope));
    }

    @GetMapping("/stats")
    public Result<StatsResponse> stats(
            @RequestParam(value = "scope", required = false) String scope,
            @AuthenticationPrincipal UserPrincipal user) {
        return Result.ok(service.stats(user, scope));
    }

    /**
     * 浏览器下载票据：Bearer Token 不能放进 &lt;a href&gt;，先换一张 5 分钟的短期票据。
     * 票据必须由 owner 或管理员申请，绑定 fileId + userId。
     */
    @GetMapping("/{fileId}/download-ticket")
    public Result<DownloadTicketResponse> downloadTicket(
            @PathVariable("fileId") String fileId,
            @AuthenticationPrincipal UserPrincipal user) {
        service.requireInfo(fileId, user);
        return Result.ok(ticketService.issue(fileId, user));
    }

    /**
     * 下载或在线预览。支持 HTTP Range，浏览器/下载器/音视频播放器只请求需要的区间；
     * {@code inline=true} 时按安全媒体类型输出 {@code Content-Disposition: inline}。
     */
    @GetMapping("/{fileId}/download")
    public ResponseEntity<InputStreamResource> download(
            @PathVariable("fileId") String fileId,
            @RequestParam(value = "ticket", required = false) String ticket,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader,
            @RequestParam(value = "inline", defaultValue = "false") boolean inline,
            @CookieValue(name = DownloadTicketService.SHARE_COOKIE, required = false) String binding,
            @AuthenticationPrincipal UserPrincipal user) {
        // 下载接口在 SecurityConfig 里放行，鉴权必须在这里完成：
        // 优先兑换票据（浏览器），否则使用 Bearer Token（脚本/curl）。两者都没有就是 401。
        UserPrincipal accessor = user;
        if (ticket != null && !ticket.isBlank()) {
            accessor = ticketService.resolve(fileId, ticket, binding);
            if (accessor == null) {
                throw AuthException.unauthorized("下载票据无效或已过期");
            }
        }
        if (accessor == null) {
            throw AuthException.unauthorized("请先登录或使用下载票据");
        }
        FileInfo info = service.requireInfo(fileId, accessor);
        return streamResponder.serve(service, info, rangeHeader, inline);
    }

    /** 兼容旧签名的重载（供单元测试直接调用） */
    public ResponseEntity<InputStreamResource> download(
            String fileId, String ticket, String rangeHeader, UserPrincipal user) {
        return download(fileId, ticket, rangeHeader, false, null, user);
    }

    @DeleteMapping("/{fileId}")
    public Result<Void> delete(@PathVariable("fileId") String fileId,
                               @RequestParam(value = "trash", defaultValue = "false") boolean trash,
                               @AuthenticationPrincipal UserPrincipal user,
                               HttpServletRequest request) {
        if (trash) {
            service.moveToTrash(fileId, user);
            audit(user, "TRASH", "FILE", fileId, null, request);
        } else {
            service.delete(fileId, user);
            audit(user, "DELETE", "FILE", fileId, null, request);
        }
        return Result.ok();
    }

    @PostMapping("/{fileId}/trash")
    public Result<Void> trash(@PathVariable("fileId") String fileId,
                              @AuthenticationPrincipal UserPrincipal user,
                              HttpServletRequest request) {
        service.moveToTrash(fileId, user);
        audit(user, "TRASH", "FILE", fileId, null, request);
        return Result.ok();
    }

    @PostMapping("/{fileId}/restore")
    public Result<FileVO> restore(@PathVariable("fileId") String fileId,
                                  @AuthenticationPrincipal UserPrincipal user,
                                  HttpServletRequest request) {
        FileVO vo = service.restoreFromTrash(fileId, user);
        audit(user, "RESTORE", "FILE", fileId, vo.fileName(), request);
        return Result.ok(vo);
    }

    @GetMapping("/trash")
    public Result<PageResponse<FileVO>> listTrash(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @AuthenticationPrincipal UserPrincipal user) {
        return Result.ok(service.listTrash(page, size, user));
    }

    @DeleteMapping("/trash")
    public Result<Map<String, Integer>> emptyTrash(@AuthenticationPrincipal UserPrincipal user,
                                                   HttpServletRequest request) {
        int cleared = service.emptyTrash(user);
        audit(user, "EMPTY_TRASH", "FILE", null, "count=" + cleared, request);
        return Result.ok(Map.of("cleared", cleared));
    }

    private void audit(UserPrincipal user, String action, String targetType,
                       String targetId, String detail, HttpServletRequest request) {
        if (auditService != null) {
            auditService.record(user, action, targetType, targetId, detail,
                    request == null ? null : request.getRemoteAddr());
        }
    }
}
