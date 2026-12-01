package com.yuzhuo.filehub.rag.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public record CreateKbRequest(
        @NotBlank(message = "知识库名称不能为空")
        @Size(max = 100, message = "知识库名称最多 100 字")
        String name,
        @Size(max = 500, message = "知识库描述最多 500 字")
        String description,
        String spaceType,
        @Size(max = 50, message = "自动同步目录最多配置 50 个")
        List<String> autoFolders
) {}
