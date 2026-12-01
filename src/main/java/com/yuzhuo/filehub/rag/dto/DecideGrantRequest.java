package com.yuzhuo.filehub.rag.dto;

import jakarta.validation.constraints.NotNull;

public record DecideGrantRequest(
        @NotNull(message = "approve 不能为空")
        Boolean approve
) {}
