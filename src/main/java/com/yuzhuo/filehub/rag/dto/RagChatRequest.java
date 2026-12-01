package com.yuzhuo.filehub.rag.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public record RagChatRequest(
        String sessionId,
        @NotBlank(message = "提问内容不能为空")
        @Size(max = 8000, message = "提问内容最多 8000 字")
        String query,
        @Size(max = 50, message = "单次最多选择 50 个知识库")
        List<String> kbIds,
        Boolean strictMode,
        Integer topK
) {}
