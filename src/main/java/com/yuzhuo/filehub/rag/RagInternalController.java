package com.yuzhuo.filehub.rag;

import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.common.Result;
import com.yuzhuo.filehub.controller.FileStreamResponder;
import com.yuzhuo.filehub.entity.FileInfo;
import com.yuzhuo.filehub.rag.dto.RagIndexStatusCallback;
import com.yuzhuo.filehub.rag.dto.RagOutboxEventVO;
import com.yuzhuo.filehub.rag.entity.KbFileBinding;
import com.yuzhuo.filehub.rag.entity.RagOutboxEvent;
import com.yuzhuo.filehub.rag.mapper.RagOutboxEventMapper;
import com.yuzhuo.filehub.service.FileStorageService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 仅供持有共享密钥的 rag-service 调用的内部端点（由 {@link RagInternalAuthFilter} 鉴权）。
 */
@RestController
@RequestMapping("/api/internal/rag")
@RequiredArgsConstructor
public class RagInternalController {

    private final FileStorageService fileStorageService;
    private final FileStreamResponder streamResponder;
    private final RagOutboxEventMapper outboxMapper;
    private final KbBindingService bindingService;
    private final RagProperties properties;

    @GetMapping("/files/{fileId}/content")
    public ResponseEntity<InputStreamResource> downloadForIndex(@PathVariable("fileId") String fileId) {
        if (!bindingService.existsActiveBindingForFile(fileId)) {
            throw new BizException(43005, "文件未绑定到任何有效知识库，拒绝索引下载：" + fileId);
        }
        FileInfo info = fileStorageService.findDoneUnchecked(fileId);
        if (info == null) {
            throw new BizException(10005, "文件不存在或尚未完成：" + fileId);
        }
        if (!bindingService.isSupportedForIndex(info.getFileName())) {
            throw new BizException(43008, "文件格式不在知识库索引白名单内，拒绝下载：" + info.getFileName());
        }
        long size = info.getFileSize() == null ? 0L : info.getFileSize();
        if (size <= 0 || size > properties.getMaxIndexFileBytes()) {
            throw new BizException(43008, "文件大小超过知识库索引上限，拒绝下载：" + fileId);
        }
        return streamResponder.serve(fileStorageService, info, null, false);
    }

    @GetMapping("/events")
    public Result<List<RagOutboxEventVO>> pullEvents(
            @RequestParam(value = "afterId", defaultValue = "0") long afterId,
            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        int safeLimit = Math.min(200, Math.max(1, limit));
        List<RagOutboxEvent> rows = outboxMapper.findAfterId(Math.max(0L, afterId), safeLimit);
        List<RagOutboxEventVO> result = rows.stream()
                .map(ev -> new RagOutboxEventVO(
                        ev.getId(),
                        ev.getEventType(),
                        ev.getKbId(),
                        ev.getFileId(),
                        ev.getFileHash(),
                        ev.getPayload(),
                        ev.getCreatedAt()))
                .toList();
        return Result.ok(result);
    }

    @GetMapping("/bindings/{kbId}/{fileId}")
    public Result<Map<String, Object>> bindingState(
            @PathVariable("kbId") String kbId,
            @PathVariable("fileId") String fileId) {
        KbFileBinding binding = bindingService.findActiveBinding(kbId, fileId);
        if (binding == null) {
            return Result.ok(Map.of("active", false));
        }
        FileInfo info = fileStorageService.findDoneUnchecked(fileId);
        if (info == null) {
            return Result.ok(Map.of("active", false));
        }
        return Result.ok(Map.of(
                "active", true,
                "fileHash", info.getFileHash(),
                "fileName", info.getFileName(),
                "relativePath", info.getRelativePath() == null ? "" : info.getRelativePath()));
    }

    @PostMapping("/index-status")
    public Result<Void> reportIndexStatus(@RequestBody @Valid RagIndexStatusCallback cb) {
        bindingService.applyIndexStatusCallback(cb);
        return Result.ok();
    }
}
