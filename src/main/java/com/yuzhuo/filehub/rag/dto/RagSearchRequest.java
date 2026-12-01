package com.yuzhuo.filehub.rag.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public record RagSearchRequest(
        @NotBlank(message = "检索问题不能为空")
        @Size(max = 8000, message = "检索问题最多 8000 字")
        String query,
        @Size(max = 50, message = "单次最多选择 50 个知识库")
        List<String> kbIds,
        Integer topK
) {}
