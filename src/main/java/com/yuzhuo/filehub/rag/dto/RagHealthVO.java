package com.yuzhuo.filehub.rag.dto;

public record RagHealthVO(
        boolean enabled,
        boolean online,
        String qdrantMode,
        String embeddingModel,
        String chatModel,
        boolean embeddingConfigured,
        boolean chatConfigured,
        boolean privateMode,
        String rerankModel,
        String message
) {}
