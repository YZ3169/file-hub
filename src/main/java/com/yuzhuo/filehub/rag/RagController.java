package com.yuzhuo.filehub.rag;

import com.yuzhuo.filehub.auth.UserPrincipal;
import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.common.Result;
import com.yuzhuo.filehub.rag.dto.RagChatRequest;
import com.yuzhuo.filehub.rag.dto.RagHealthVO;
import com.yuzhuo.filehub.rag.dto.RagMessageVO;
import com.yuzhuo.filehub.rag.dto.RagSearchHitVO;
import com.yuzhuo.filehub.rag.dto.RagSearchRequest;
import com.yuzhuo.filehub.rag.dto.RagSessionVO;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

@RestController
@RequestMapping("/api/rag")
@RequiredArgsConstructor
@Tag(name = "RAG 问答", description = "健康检查、混合检索、多轮对话历史与 SSE 问答")
public class RagController {

    private final RagProxyService proxyService;
    private final RagSessionService sessionService;
    private final RagProperties ragProperties;

    public record CreateSessionRequest(String title, List<String> kbIds, Boolean strictMode) {}

    private void requireRagEnabled() {
        if (!ragProperties.isEnabled()) {
            throw new BizException(43012, "知识库 / RAG 功能未开启");
        }
    }

    @GetMapping("/health")
    public Result<RagHealthVO> health() {
        return Result.ok(proxyService.health());
    }

    @PostMapping("/search")
    public Result<List<RagSearchHitVO>> search(@RequestBody @Valid RagSearchRequest req,
                                               @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(proxyService.search(req, user));
    }

    @GetMapping("/sessions")
    public Result<List<RagSessionVO>> listSessions(@AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(sessionService.listSessions(user));
    }

    @PostMapping("/sessions")
    public Result<RagSessionVO> createSession(@RequestBody(required = false) CreateSessionRequest req,
                                              @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        String title = req != null ? req.title() : null;
        List<String> kbIds = req != null ? req.kbIds() : null;
        return Result.ok(sessionService.createSession(title, kbIds, true, user));
    }

    @DeleteMapping("/sessions/{sessionId}")
    public Result<Void> deleteSession(@PathVariable("sessionId") String sessionId,
                                      @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        sessionService.deleteSession(sessionId, user);
        return Result.ok();
    }

    @GetMapping("/sessions/{sessionId}/messages")
    public Result<List<RagMessageVO>> listMessages(@PathVariable("sessionId") String sessionId,
                                                   @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return Result.ok(sessionService.listMessages(sessionId, user));
    }

    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody @Valid RagChatRequest req,
                                 @AuthenticationPrincipal UserPrincipal user) {
        requireRagEnabled();
        return proxyService.streamChat(req, user);
    }
}
