package com.yuzhuo.filehub.dto;

import jakarta.validation.constraints.NotNull;

/**
 * 文件库在线原地保存文本请求体。
 */
public record SaveTextFileRequest(
        @NotNull(message = "文本内容不能为空")
        String content,
        String expectedFileHash
) {
    public SaveTextFileRequest(String content) {
        this(content, null);
    }
}
