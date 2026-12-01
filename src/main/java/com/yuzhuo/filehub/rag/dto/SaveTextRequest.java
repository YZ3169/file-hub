package com.yuzhuo.filehub.rag.dto;

import jakarta.validation.constraints.NotNull;

public record SaveTextRequest(
        @NotNull(message = "文本内容不能为空")
        String content,
        String expectedFileHash
) {
    public SaveTextRequest(String content) {
        this(content, null);
    }
}
