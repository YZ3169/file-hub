package com.yuzhuo.filehub.rag;

/**
 * 核心文件生命周期事件：由 FileStorageService / FolderService 发布，供 RAG 绑定同步消费。
 */
public record FileLifecycleEvent(
        Type type,
        String fileId,
        Long ownerId,
        String fileName,
        String relativePath,
        String fileHash,
        long fileSize) {

    public enum Type {
        READY,
        UPDATED,
        MOVED,
        TRASHED,
        RESTORED,
        DELETED
    }
}
