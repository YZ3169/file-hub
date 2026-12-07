package com.yuzhuo.filehub.rag;

import com.yuzhuo.filehub.common.Result;
import com.yuzhuo.filehub.rag.dto.ChatConfigUpdate;
import com.yuzhuo.filehub.rag.dto.ChatConfigVO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 所有知识库共享 AI 模型配置，由 SecurityConfig 限制为系统管理员。 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/admin/rag/chat-config")
public class RagConfigController {
    private final RagProxyService proxy;

    @GetMapping
    public Result<ChatConfigVO> read() {
        return Result.ok(proxy.chatConfig("GET", null));
    }

    @PutMapping
    public Result<ChatConfigVO> save(@Valid @RequestBody ChatConfigUpdate update) {
        return Result.ok(proxy.chatConfig("PUT", update));
    }

    @PostMapping("/test")
    public Result<Void> test(@Valid @RequestBody ChatConfigUpdate update) {
        proxy.chatConfig("POST", update);
        return Result.ok();
    }

    @DeleteMapping
    public Result<ChatConfigVO> reset() {
        return Result.ok(proxy.chatConfig("DELETE", null));
    }
}
