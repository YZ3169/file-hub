package com.yuzhuo.filehub.rag.dto;

import java.time.LocalDateTime;
import java.util.List;

public record RagSessionVO(
        String sessionId,
        String title,
        List<String> kbIds,
        boolean strictMode,
        LocalDateTime createTime,
        LocalDateTime updateTime
) {}
