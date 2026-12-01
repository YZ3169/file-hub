package com.yuzhuo.filehub.rag.dto;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Size;

import java.util.List;

public record BindFilesRequest(
        @Size(max = 500, message = "单次最多绑定 500 个文件")
        List<String> fileIds,
        @Size(max = 4096, message = "目录路径过长")
        String folderPath
) {
    @AssertTrue(message = "请至少提供一个待绑定文件或目录路径")
    public boolean isTargetPresent() {
        boolean hasFiles = fileIds != null && fileIds.stream().anyMatch(id -> id != null && !id.isBlank());
        boolean hasFolder = folderPath != null && !folderPath.isBlank();
        return hasFiles || hasFolder;
    }
}
