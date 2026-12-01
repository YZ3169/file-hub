package com.yuzhuo.filehub.rag.dto;

public record RagSearchHitVO(
        int index,
        String kbId,
        String fileId,
        String fileName,
        String relativePath,
        Integer pageNo,
        String heading,
        String snippet,
        double score,
        String retrievalMode
) {}
