package com.yuzhuo.filehub.rag.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record ChatConfigVO(String baseUrl, String model, boolean hasApiKey, boolean overridden,
                           boolean privateMode, String ollamaBaseUrl, Endpoint embedding, Endpoint rerank) {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Endpoint(String baseUrl, String model, boolean hasApiKey) {}
}
