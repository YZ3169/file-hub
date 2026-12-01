package com.yuzhuo.filehub.rag.dto;

import java.time.LocalDateTime;
import java.util.List;

public record KbSpaceVO(
        String kbId,
        String name,
        String description,
        String spaceType,
        Long ownerId,
        String ownerUsername,
        String myRole,
        List<String> autoFolders,
        long fileCount,
        long searchableCount,
        LocalDateTime createTime,
        LocalDateTime updateTime
) {}
