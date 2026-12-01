package com.yuzhuo.filehub.rag.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record RagIndexStatusCallback(
        @NotBlank String kbId,
        @NotBlank String fileId,
        @NotBlank String fileHash,
        @NotBlank
        @Pattern(regexp = "PENDING|INDEXING|FTS_ONLY|READY|FAILED|SKIPPED", message = "不支持的索引状态")
        String indexStatus,
        int chunkCount,
        String errorMessage
) {}
