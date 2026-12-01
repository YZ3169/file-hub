package com.yuzhuo.filehub.rag;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * RAG 知识库与外部 rag-service 连接配置。
 */
@Data
@ConfigurationProperties(prefix = "file-hub.rag")
public class RagProperties {

    private static final Set<String> PLACEHOLDER_SECRETS = Set.of("change-me-local-secret");

    /** 是否启用知识库与 RAG 问答功能 */
    private boolean enabled = false;

    /** rag-service 地址（桌面端默认回环，服务端指向容器） */
    private String baseUrl = "http://127.0.0.1:8090";

    /** 与 rag-service 双向鉴权的共享密钥，由 FILE_HUB_RAG_INTERNAL_SECRET 注入 */
    private String internalSecret = "";

    /** 探活与普通转发连接超时（毫秒） */
    private int connectTimeoutMs = 2000;

    /** 普通同步请求读取超时（毫秒） */
    private int readTimeoutMs = 30000;

    /** 流式问答超时（毫秒） */
    private long streamTimeoutMs = 180000L;

    /** Outbox 定时推送间隔（毫秒） */
    private long dispatchIntervalMs = 3000L;

    /** 单次批量推送事件数 */
    private int dispatchBatchSize = 50;

    /** 最大推送重试次数 */
    private int maxRetries = 8;

    /** 已送达 Outbox 历史事件保留天数（≤ 0 表示不自动清理） */
    private int outboxRetentionDays = 7;

    /** Outbox 历史清理任务执行间隔（毫秒） */
    private long outboxCleanupIntervalMs = 3600000L;

    /** 允许纳入 RAG 索引的最大单文件字节数（默认 50MB） */
    private long maxIndexFileBytes = 52428800L;

    /** 允许团队在线文本编辑的最大单文件字节数（默认 5MB） */
    private long maxTextEditBytes = 5242880L;

    /** 默认个人知识库名称 */
    private String defaultPersonalKbName = "个人知识库";

    /** 允许解析建索引的扩展名白名单 */
    private List<String> allowedExtensions = List.of(
            "md", "markdown", "txt", "pdf", "docx", "xlsx", "pptx",
            "csv", "tsv", "json", "yml", "yaml", "toml", "ini", "conf", "properties",
            "xml", "html", "htm", "css", "scss", "js", "mjs", "cjs", "ts", "tsx", "jsx", "vue",
            "java", "kt", "kts", "py", "go", "rs", "c", "h", "cpp", "hpp", "cs", "sh", "sql", "log"
    );

    /** 允许团队成员在线纯文本编辑的扩展名白名单 */
    private List<String> textEditableExtensions = List.of(
            "md", "markdown", "txt", "csv", "tsv", "json", "yml", "yaml", "toml", "ini",
            "conf", "properties", "xml", "html", "htm", "css", "scss", "js", "mjs", "cjs",
            "ts", "tsx", "jsx", "vue", "java", "kt", "kts", "py", "go", "rs", "c", "h",
            "cpp", "hpp", "cs", "sh", "sql", "log"
    );

    public static boolean isValidInternalSecret(String secret) {
        if (secret == null) {
            return false;
        }
        String cleaned = secret.trim();
        return !cleaned.isEmpty() && !PLACEHOLDER_SECRETS.contains(cleaned.toLowerCase(Locale.ROOT));
    }

    public boolean hasValidInternalSecret() {
        return isValidInternalSecret(internalSecret);
    }

    public boolean isSupportedForIndex(String fileName) {
        String ext = extensionOf(fileName);
        if (ext.isEmpty()) {
            String lower = fileName == null ? "" : fileName.trim().toLowerCase(Locale.ROOT);
            return "readme".equals(lower) || "license".equals(lower) || "dockerfile".equals(lower);
        }
        return allowedExtensions.stream().anyMatch(e -> e.equalsIgnoreCase(ext));
    }

    public boolean isTextEditable(String fileName) {
        String ext = extensionOf(fileName);
        if (ext.isEmpty()) {
            String lower = fileName == null ? "" : fileName.trim().toLowerCase(Locale.ROOT);
            return "readme".equals(lower) || "license".equals(lower);
        }
        return textEditableExtensions.stream().anyMatch(e -> e.equalsIgnoreCase(ext));
    }

    private static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
