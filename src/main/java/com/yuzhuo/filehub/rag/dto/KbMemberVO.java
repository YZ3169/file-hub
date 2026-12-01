package com.yuzhuo.filehub.rag.dto;

import java.time.LocalDateTime;

public record KbMemberVO(
        Long userId,
        String username,
        String role,
        LocalDateTime createTime
) {}
