package com.yuzhuo.filehub.rag.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

public record CreateEditGrantRequest(
        @NotBlank(message = "被授权成员用户名不能为空")
        String username,
        @Size(max = 500, message = "授权说明最多 500 字")
        String reason,
        LocalDateTime expiresAt
) {}
