package com.yuzhuo.filehub.rag.dto;

import java.time.LocalDateTime;

public record KbFileVO(
        String kbId,
        String fileId,
        String fileHash,
        String fileName,
        String relativePath,
        Long ownerId,
        String ownerUsername,
        String bindSource,
        String indexStatus,
        int chunkCount,
        String errorMessage,
        boolean canEdit,
        boolean textEditable,
        boolean hasPendingEditRequest,
        LocalDateTime indexedAt,
        LocalDateTime updateTime
) {}
