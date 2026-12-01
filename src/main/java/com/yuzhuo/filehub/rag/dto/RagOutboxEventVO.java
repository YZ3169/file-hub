package com.yuzhuo.filehub.rag.dto;

import java.time.LocalDateTime;

public record RagOutboxEventVO(
        Long id,
        String eventType,
        String kbId,
        String fileId,
        String fileHash,
        String payload,
        LocalDateTime createdAt
) {}
