package com.yuzhuo.filehub.rag;

import com.yuzhuo.filehub.auth.AuthException;
import com.yuzhuo.filehub.auth.DownloadTicketService;
import com.yuzhuo.filehub.auth.UserPrincipal;
import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.common.Result;
import com.yuzhuo.filehub.controller.FileStreamResponder;
import com.yuzhuo.filehub.dto.CreateTextFileRequest;
import com.yuzhuo.filehub.dto.DownloadTicketResponse;
import com.yuzhuo.filehub.dto.FileVO;
import com.yuzhuo.filehub.entity.FileInfo;
import com.yuzhuo.filehub.rag.dto.BindFilesRequest;
import com.yuzhuo.filehub.rag.dto.CreateEditGrantRequest;
import com.yuzhuo.filehub.rag.dto.CreateKbRequest;
import com.yuzhuo.filehub.rag.dto.DecideGrantRequest;
import com.yuzhuo.filehub.rag.dto.EditGrantRequest;
import com.yuzhuo.filehub.rag.dto.KbEditGrantVO;
import com.yuzhuo.filehub.rag.dto.KbFileVO;
import com.yuzhuo.filehub.rag.dto.KbMemberVO;
import com.yuzhuo.filehub.rag.dto.KbSpaceVO;
import com.yuzhuo.filehub.rag.dto.SaveTextRequest;
import com.yuzhuo.filehub.rag.dto.UpdateKbRequest;
import com.yuzhuo.filehub.rag.dto.UpsertMemberRequest;
import com.yuzhuo.filehub.rag.entity.KbMember;
import com.yuzhuo.filehub.service.AuditService;
import com.yuzhuo.filehub.service.FileStorageService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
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
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/kb")
@RequiredArgsConstructor
@Tag(name = "知识库", description = "个人/团队知识库空间、文档绑定、原文预览与主动授权编辑")
public class KbController {

    private final KbSpaceService spaceService;
    private final KbBindingService bindingService;
    private final KbEditGrantService editGrantService;
    private final DownloadTicketService ticketService;
    private final FileStorageService fileStorageService;
    private final FileStreamResponder streamResponder;
    private final RagProperties ragProperties;
    private AuditService auditService;

    @Autowired(required = false)
    public void setAuditService(AuditService auditService) {
        this.auditService = auditService;
    }

    private void requireRagEnabled() {
        if (!ragProperties.isEnabled()) {
            throw new BizException(43012, "知识库 / RAG 功能未开启");
        }
    }

    @GetMapping
    public Result<List<KbSpaceVO>> listSpaces(@AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(spaceService.listSpaces(user));
    }

    @PostMapping
    public Result<KbSpaceVO> createSpace(@RequestBody @Valid CreateKbRequest req,
                                         @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(spaceService.createSpace(req, user));
    }

    @PutMapping("/{kbId}")
    public Result<KbSpaceVO> updateSpace(@PathVariable("kbId") String kbId,
                                         @RequestBody @Valid UpdateKbRequest req,
                                         @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(spaceService.updateSpace(kbId, req, user));
    }

    @DeleteMapping("/{kbId}")
    public Result<Void> deleteSpace(@PathVariable("kbId") String kbId,
                                    @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        spaceService.deleteSpace(kbId, user);
        return Result.ok();
    }

    @GetMapping("/{kbId}/members")
    public Result<List<KbMemberVO>> listMembers(@PathVariable("kbId") String kbId,
                                                @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(spaceService.listMembers(kbId, user));
    }

    @PostMapping("/{kbId}/members")
    public Result<KbMemberVO> upsertMember(@PathVariable("kbId") String kbId,
                                           @RequestBody @Valid UpsertMemberRequest req,
                                           @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(spaceService.upsertMember(kbId, req, user));
    }

    @DeleteMapping("/{kbId}/members/{userId}")
    public Result<Void> removeMember(@PathVariable("kbId") String kbId,
                                     @PathVariable("userId") Long userId,
                                     @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        spaceService.removeMember(kbId, userId, user);
        return Result.ok();
    }

    @GetMapping("/{kbId}/files")
    public Result<List<KbFileVO>> listFiles(@PathVariable("kbId") String kbId,
                                            @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(bindingService.listFiles(kbId, user));
    }

    @PostMapping("/{kbId}/files")
    public Result<Map<String, Integer>> bindFiles(@PathVariable("kbId") String kbId,
                                                  @RequestBody @Valid BindFilesRequest req,
                                                  @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(bindingService.bindFiles(kbId, req, user));
    }

    @DeleteMapping("/{kbId}/files/{fileId}")
    public Result<Void> unbindFile(@PathVariable("kbId") String kbId,
                                   @PathVariable("fileId") String fileId,
                                   @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        bindingService.unbindFile(kbId, fileId, user);
        return Result.ok();
    }

    @PostMapping("/{kbId}/reindex")
    public Result<Map<String, Integer>> reindex(@PathVariable("kbId") String kbId,
                                                @RequestParam(value = "fileId", required = false) String fileId,
                                                @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(Map.of("queued", bindingService.reindex(kbId, fileId, user)));
    }

    @GetMapping("/{kbId}/files/{fileId}/download-ticket")
    public Result<DownloadTicketResponse> downloadTicket(@PathVariable("kbId") String kbId,
                                                         @PathVariable("fileId") String fileId,
                                                         @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        spaceService.requireMember(kbId, user, KbMember.ROLE_VIEWER);
        bindingService.requireActiveBinding(kbId, fileId);
        FileInfo info = fileStorageService.findDoneUnchecked(fileId);
        if (info == null) {
            throw new BizException(10005, "文件不存在或已失效：" + fileId);
        }
        return Result.ok(ticketService.issueForKb(fileId, kbId, user));
    }

    @GetMapping("/{kbId}/files/{fileId}/content")
    public ResponseEntity<InputStreamResource> previewContent(
            @PathVariable("kbId") String kbId,
            @PathVariable("fileId") String fileId,
            @RequestParam(value = "ticket", required = false) String ticket,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader,
            @RequestParam(value = "inline", defaultValue = "false") boolean inline,
            @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        UserPrincipal accessor = user;
        if (ticket != null && !ticket.isBlank()) {
            accessor = ticketService.resolveForKb(fileId, kbId, ticket);
            if (accessor == null) {
                throw AuthException.unauthorized("知识库预览票据无效或已过期");
            }
        }
        if (accessor == null) {
            throw AuthException.unauthorized("请先登录或使用有效预览票据");
        }
        spaceService.requireMember(kbId, accessor, KbMember.ROLE_VIEWER);
        bindingService.requireActiveBinding(kbId, fileId);
        FileInfo info = fileStorageService.findDoneUnchecked(fileId);
        if (info == null) {
            throw new BizException(10005, "文件不存在或已失效：" + fileId);
        }
        return streamResponder.serve(fileStorageService, info, rangeHeader, inline);
    }

    @PostMapping("/{kbId}/files/{fileId}/edit-requests")
    public Result<KbEditGrantVO> requestEdit(@PathVariable("kbId") String kbId,
                                             @PathVariable("fileId") String fileId,
                                             @RequestBody(required = false) @Valid EditGrantRequest req,
                                             @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(editGrantService.requestEdit(kbId, fileId, req, user));
    }

    @PostMapping("/{kbId}/files/{fileId}/edit-grants")
    public Result<KbEditGrantVO> grantEdit(@PathVariable("kbId") String kbId,
                                           @PathVariable("fileId") String fileId,
                                           @RequestBody @Valid CreateEditGrantRequest req,
                                           @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(editGrantService.grantEdit(kbId, fileId, req, user));
    }

    @GetMapping("/{kbId}/files/{fileId}/edit-grants")
    public Result<List<KbEditGrantVO>> listFileGrants(@PathVariable("kbId") String kbId,
                                                      @PathVariable("fileId") String fileId,
                                                      @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(editGrantService.listGrantsForFile(kbId, fileId, user));
    }

    @GetMapping("/edit-grants/pending")
    public Result<List<KbEditGrantVO>> listPendingGrants(@AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(editGrantService.listPendingForOwner(user));
    }

    @GetMapping("/edit-grants/pending-count")
    public Result<Map<String, Long>> pendingCount(@AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(Map.of("count", editGrantService.countPendingForOwner(user)));
    }

    @PostMapping("/edit-grants/{grantId}/decide")
    public Result<KbEditGrantVO> decideGrant(@PathVariable("grantId") Long grantId,
                                             @RequestBody @Valid DecideGrantRequest req,
                                             @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(editGrantService.decideGrant(grantId, Boolean.TRUE.equals(req.approve()), user));
    }

    @DeleteMapping("/edit-grants/{grantId}")
    public Result<Void> revokeGrant(@PathVariable("grantId") Long grantId,
                                    @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        editGrantService.revokeGrant(grantId, user);
        return Result.ok();
    }

    @PutMapping(value = "/{kbId}/files/{fileId}/content", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<FileVO> overwriteFileMultipart(@PathVariable("kbId") String kbId,
                                                 @PathVariable("fileId") String fileId,
                                                 @RequestPart("file") MultipartFile file,
                                                 @RequestParam(value = "expectedFileHash", required = false) String expectedFileHash,
                                                 @AuthenticationPrincipal UserPrincipal user,
                                                 HttpServletRequest request) throws IOException {
        requireRagEnabled();
        try (InputStream in = file.getInputStream()) {
            FileVO vo = editGrantService.overwriteFile(kbId, fileId, in, file.getSize(), expectedFileHash, user);
            audit(user, "KB_OVERWRITE", "FILE", fileId, "kbId=" + kbId + " name=" + vo.fileName(), request);
            return Result.ok(vo);
        }
    }

    @PutMapping(value = "/{kbId}/files/{fileId}/content", consumes = "!" + MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<FileVO> overwriteFileStream(@PathVariable("kbId") String kbId,
                                              @PathVariable("fileId") String fileId,
                                              @RequestParam(value = "expectedFileHash", required = false) String expectedFileHash,
                                              @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatchHeader,
                                              @AuthenticationPrincipal UserPrincipal user,
                                              HttpServletRequest request) throws IOException {
        requireRagEnabled();
        String expected = (expectedFileHash != null && !expectedFileHash.isBlank()) ? expectedFileHash : ifMatchHeader;
        try (InputStream in = request.getInputStream()) {
            FileVO vo = editGrantService.overwriteFile(
                    kbId, fileId, in, request.getContentLengthLong(), expected, user);
            audit(user, "KB_OVERWRITE", "FILE", fileId, "kbId=" + kbId + " name=" + vo.fileName(), request);
            return Result.ok(vo);
        }
    }

    @PostMapping("/{kbId}/files/text")
    public Result<FileVO> createText(@PathVariable("kbId") String kbId,
                                     @RequestBody @Valid CreateTextFileRequest req,
                                     @AuthenticationPrincipal UserPrincipal user,
                                     HttpServletRequest request) {
        requireRagEnabled();
        FileVO vo = editGrantService.createTextFile(
                kbId, req.fileName(), req.dir(), req.content(), Boolean.TRUE.equals(req.overwrite()), user);
        audit(user, "KB_CREATE_TEXT", "FILE", vo.fileId(), "kbId=" + kbId + " name=" + vo.fileName(), request);
        return Result.ok(vo);
    }

    @PutMapping("/{kbId}/files/{fileId}/text")
    public Result<FileVO> saveText(@PathVariable("kbId") String kbId,
                                   @PathVariable("fileId") String fileId,
                                   @RequestBody @Valid SaveTextRequest req,
                                   @AuthenticationPrincipal UserPrincipal user,
                                   HttpServletRequest request) {
        requireRagEnabled();
        FileVO vo = editGrantService.saveText(kbId, fileId, req.content(), req.expectedFileHash(), user);
        audit(user, "KB_EDIT_TEXT", "FILE", fileId, "kbId=" + kbId + " name=" + vo.fileName(), request);
        return Result.ok(vo);
    }

    private void audit(UserPrincipal user, String action, String targetType,
                       String targetId, String detail, HttpServletRequest request) {
        if (auditService != null) {
            auditService.record(user, action, targetType, targetId, detail,
                    request == null ? null : request.getRemoteAddr());
        }
    }
}
