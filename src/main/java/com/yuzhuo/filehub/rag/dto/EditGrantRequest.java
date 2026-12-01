package com.yuzhuo.filehub.rag.dto;

import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

public record EditGrantRequest(
        @Size(max = 500, message = "申请理由最多 500 字")
        String reason,
        LocalDateTime expiresAt
) {}
