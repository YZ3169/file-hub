package com.yuzhuo.filehub.rag.dto;

import jakarta.validation.constraints.Size;

import java.util.List;

public record UpdateKbRequest(
        @Size(max = 100, message = "知识库名称最多 100 字")
        String name,
        @Size(max = 500, message = "知识库描述最多 500 字")
        String description,
        @Size(max = 50, message = "自动同步目录最多配置 50 个")
        List<String> autoFolders
) {}
