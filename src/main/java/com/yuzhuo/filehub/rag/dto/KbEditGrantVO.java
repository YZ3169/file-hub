package com.yuzhuo.filehub.rag.dto;

import java.time.LocalDateTime;

public record KbEditGrantVO(
        Long id,
        String kbId,
        String kbName,
        String fileId,
        String fileName,
        Long ownerId,
        String ownerUsername,
        Long granteeUserId,
        String granteeUsername,
        String initiatedBy,
        String status,
        String reason,
        LocalDateTime expiresAt,
        LocalDateTime decidedAt,
        LocalDateTime createTime
) {}
