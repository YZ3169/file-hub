package com.yuzhuo.filehub.rag.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

public record ChatConfigUpdate(
        @Size(max = 2048) String baseUrl,
        @Size(max = 256) String model,
        @Size(max = 4096) String apiKey,
        Boolean enabled, Boolean privateMode, String kind,
        @Valid Endpoint embedding, @Valid Endpoint rerank) {
    public record Endpoint(@Size(max = 2048) String baseUrl, @Size(max = 256) String model,
                           @Size(max = 4096) String apiKey, Boolean enabled) {
        @Override
        public String toString() { return "Endpoint[redacted]"; }
    }

    @Override
    public String toString() {
        return "ChatConfigUpdate[redacted]";
    }
}
