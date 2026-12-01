package com.yuzhuo.filehub.rag.dto;

import jakarta.validation.constraints.NotBlank;

public record UpsertMemberRequest(
        @NotBlank(message = "用户名不能为空")
        String username,
        @NotBlank(message = "成员角色不能为空")
        String role
) {}
