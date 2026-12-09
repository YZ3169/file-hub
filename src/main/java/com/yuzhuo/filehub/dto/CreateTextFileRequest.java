package com.yuzhuo.filehub.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * 在线新建文本文档请求体，供文件库与知识库新建入口复用。
 */
public record CreateTextFileRequest(
        @NotBlank(message = "文件名不能为空")
        String fileName,
        String dir,
        @NotNull(message = "文本内容不能为空")
        String content,
        Boolean overwrite
) {
    public CreateTextFileRequest(String fileName, String dir, String content) {
        this(fileName, dir, content, false);
    }
}
