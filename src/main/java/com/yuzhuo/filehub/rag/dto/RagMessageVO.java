package com.yuzhuo.filehub.rag.dto;

import java.time.LocalDateTime;
import java.util.List;

public record RagMessageVO(
        Long id,
        String sessionId,
        String role,
        String content,
        List<RagSearchHitVO> citations,
        String retrievalMode,
        LocalDateTime createTime
) {}
