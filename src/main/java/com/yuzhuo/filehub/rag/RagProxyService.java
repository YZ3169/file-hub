package com.yuzhuo.filehub.rag;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuo.filehub.auth.UserPrincipal;
import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.rag.dto.ChatConfigUpdate;
import com.yuzhuo.filehub.rag.dto.ChatConfigVO;
import com.yuzhuo.filehub.rag.dto.RagChatRequest;
import com.yuzhuo.filehub.rag.dto.RagHealthVO;
import com.yuzhuo.filehub.rag.dto.RagSearchHitVO;
import com.yuzhuo.filehub.rag.dto.RagSearchRequest;
import com.yuzhuo.filehub.rag.dto.RagSessionVO;
import com.yuzhuo.filehub.rag.entity.KbFileBinding;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 同源 RAG 代理服务：校验访问权限后将检索与流式问答转发至 rag-service，并持久化会话上下文。
 */
@Slf4j
@Service
public class RagProxyService {

    private static final int MAX_HEALTH_BODY_BYTES = 64 * 1024;
    private static final int MAX_SEARCH_BODY_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ERROR_BODY_BYTES = 4 * 1024;
    private static final int MAX_SSE_BUFFER_CHARS = 512 * 1024;
    private static final int HISTORY_LIMIT = 6;

    private final RagProperties properties;
    private final KbSpaceService spaceService;
    private final RagSessionService sessionService;
    private final RagOutboxDispatcher outboxDispatcher;
    private final KbBindingService bindingService;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final ThreadPoolExecutor streamExecutor;

    public RagProxyService(RagProperties properties,
                           KbSpaceService spaceService,
                           RagSessionService sessionService,
                           RagOutboxDispatcher outboxDispatcher,
                           KbBindingService bindingService,
                           ObjectMapper objectMapper) {
        this.properties = properties;
        this.spaceService = spaceService;
        this.sessionService = sessionService;
        this.outboxDispatcher = outboxDispatcher;
        this.bindingService = bindingService;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(500, properties.getConnectTimeoutMs())))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        AtomicInteger threadSeq = new AtomicInteger(1);
        this.streamExecutor = new ThreadPoolExecutor(
                4,
                32,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "rag-sse-proxy-" + threadSeq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    @PreDestroy
    public void shutdown() {
        streamExecutor.shutdownNow();
    }

    public RagHealthVO health() {
        if (!properties.isEnabled()) {
            return new RagHealthVO(false, false, "", "", "", false, false, false, "", "RAG 功能未开启");
        }
        try {
            String base = properties.getBaseUrl().replaceAll("/+$", "");
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(base + "/health"))
                    .timeout(Duration.ofMillis(1500))
                    .GET()
                    .build();
            HttpResponse<InputStream> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = resp.body()) {
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    String text = readBoundedUtf8(body, MAX_HEALTH_BODY_BYTES);
                    JsonNode node = objectMapper.readTree(text);
                    return new RagHealthVO(
                            true,
                            true,
                            node.path("qdrantMode").asText("local"),
                            node.path("embeddingModel").asText(""),
                            node.path("chatModel").asText(""),
                            node.path("embeddingConfigured").asBoolean(false),
                            node.path("chatConfigured").asBoolean(false),
                            node.path("privateMode").asBoolean(false),
                            node.path("rerankModel").asText(""),
                            node.path("message").asText("RAG 服务运行正常"));
                }
                return new RagHealthVO(true, false, "", "", "", false, false, false, "",
                        "RAG 服务返回异常状态码：" + resp.statusCode());
            }
        } catch (Exception e) {
            return new RagHealthVO(true, false, "", "", "", false, false, false, "",
                    "RAG 服务未连接（仅影响知识库检索与问答，不影响文件上传与管理）");
        }
    }

    ChatConfigVO chatConfig(String method, ChatConfigUpdate update) {
        if (!properties.isEnabled()) {
            throw new BizException(43012, "RAG 功能未开启");
        }
        try {
            String base = properties.getBaseUrl().replaceAll("/+$", "");
            boolean test = "POST".equals(method);
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/internal/chat/config" + (test ? "/test" : "")))
                    .timeout(Duration.ofSeconds(test ? 25 : 5))
                    .header(RagInternalAuthFilter.HEADER_SECRET, properties.getInternalSecret().trim())
                    .header("Content-Type", "application/json")
                    .method(method, update == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(update)))
                    .build();
            HttpResponse<InputStream> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = resp.body()) {
                // 仅返回白名单字段，不记录或透传可能携带凭据的上游错误正文。
                return switch (resp.statusCode()) {
                    case 200 -> objectMapper.readValue(readBoundedUtf8(body, MAX_HEALTH_BODY_BYTES), ChatConfigVO.class);
                    case 400 -> throw new BizException(10001, "请检查模型名称和 API 地址，公网地址需使用 HTTPS，且不能包含账号、查询参数或片段");
                    case 409 -> throw new BizException(10001, "请填写 API Key，更换服务地址后需重新输入密钥");
                    case 403 -> throw new BizException(10001, "完全私有模式仅允许本机、Docker 宿主机或私有 IP 地址。请检查所有启用的模型");
                    case 423 -> throw new BizException(43014, "正在处理文档或模型请求，请稍后再保存");
                    case 502 -> throw new BizException(50301, "连接测试失败，请检查服务地址、模型名称、API Key 和接口兼容性");
                    case 504 -> throw new BizException(50301, "连接测试超时，请确认模型已启动并可从 RAG 服务访问");
                    case 422 -> throw new BizException(10001, "请检查模型配置，API Key 不能包含空格或非英文符号");
                    case 404 -> throw new BizException(50301, "请先将 rag-service 更新至支持模型设置的版本");
                    default -> throw new BizException(50301, "AI 模型配置服务暂不可用，请检查 RAG 服务连接和内部鉴权");
                };
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(50301, "模型配置请求已中断");
        } catch (IOException | IllegalArgumentException e) {
            throw new BizException(50301, "无法连接 AI 模型配置服务，请检查 RAG 服务");
        }
    }

    public List<RagSearchHitVO> search(RagSearchRequest req, UserPrincipal user) {
        if (!properties.isEnabled()) {
            throw new BizException(43012, "RAG 功能未开启");
        }
        List<String> kbIds = spaceService.resolveAuthorizedKbIds(req.kbIds(), user);
        if (kbIds.isEmpty()) {
            return List.of();
        }
        if (!outboxDispatcher.flushPendingRemovals(kbIds)) {
            throw new BizException(50301, "待清理的已删除文档索引尚未同步完成，请稍后重试");
        }
        int topK = req.topK() == null ? 6 : Math.min(20, Math.max(1, req.topK()));
        try {
            String base = properties.getBaseUrl().replaceAll("/+$", "");
            String body = objectMapper.writeValueAsString(Map.of(
                    "query", req.query(),
                    "kb_ids", kbIds,
                    "top_k", topK));
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(base + "/internal/search"))
                    .timeout(Duration.ofMillis(Math.max(1000, properties.getReadTimeoutMs())))
                    .header("Content-Type", "application/json")
                    .header(RagInternalAuthFilter.HEADER_SECRET, properties.getInternalSecret().trim())
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<InputStream> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream respBody = resp.body()) {
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    String errBody = readBoundedUtf8(respBody, MAX_ERROR_BODY_BYTES);
                    log.warn("RAG 检索服务返回异常 status={} body={}", resp.statusCode(), errBody);
                    throw new BizException(50301, "RAG 检索服务返回错误：" + resp.statusCode());
                }
                String json = readBoundedUtf8(respBody, MAX_SEARCH_BODY_BYTES);
                JsonNode root = objectMapper.readTree(json);
                JsonNode hitsNode = root.path("hits");
                List<RagSearchHitVO> hits = objectMapper.readValue(hitsNode.toString(), new TypeReference<>() {});
                if (hits.isEmpty()) {
                    return hits;
                }
                Set<String> fileIds = new LinkedHashSet<>();
                for (RagSearchHitVO hit : hits) {
                    if (hit.fileId() != null && !hit.fileId().isBlank()) {
                        fileIds.add(hit.fileId());
                    }
                }
                Map<String, KbFileBinding> activeBindings = bindingService.findActiveBindingsByFileIds(fileIds);
                return hits.stream()
                        .filter(hit -> activeBindings.containsKey(hit.kbId() + ":" + hit.fileId()))
                        .toList();
            }
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.warn("RAG 检索转发失败：{}", e.getMessage());
            throw new BizException(50301, "RAG 服务暂时不可用，请确认 rag-service 已启动");
        }
    }

    public SseEmitter streamChat(RagChatRequest req, UserPrincipal user) {
        if (!properties.isEnabled()) {
            throw new BizException(43012, "RAG 功能未开启");
        }
        List<String> kbIds = spaceService.resolveAuthorizedKbIds(req.kbIds(), user);
        if (kbIds.isEmpty()) {
            throw new BizException(43001, "请先选择至少一个可用的知识库");
        }
        if (!outboxDispatcher.flushPendingRemovals(kbIds)) {
            throw new BizException(50301, "待清理的已删除文档索引尚未同步完成，请稍后重试");
        }
        boolean strictMode = true;
        int topK = req.topK() == null ? 6 : Math.min(12, Math.max(1, req.topK()));
        RagSessionVO session = sessionService.ensureSession(req.sessionId(), user, kbIds, strictMode, req.query());
        List<Map<String, String>> history = sessionService.listRecentHistory(session.sessionId(), user, HISTORY_LIMIT);
        sessionService.appendMessage(session.sessionId(), "user", req.query(), null, null);

        SseEmitter emitter = new SseEmitter(properties.getStreamTimeoutMs());
        try {
            streamExecutor.execute(() -> relayStream(emitter, session.sessionId(), req.query(), kbIds, strictMode, topK, history));
        } catch (RejectedExecutionException e) {
            throw new BizException(43014, "当前问答并发繁忙，请稍后再试");
        }
        return emitter;
    }

    private void relayStream(SseEmitter emitter,
                             String sessionId,
                             String query,
                             List<String> kbIds,
                             boolean strictMode,
                             int topK,
                             List<Map<String, String>> history) {
        StringBuilder answer = new StringBuilder();
        String citationsJson = null;
        String retrievalMode = "HYBRID";
        boolean savedAssistant = false;
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicReference<CompletableFuture<HttpResponse<InputStream>>> futureRef = new AtomicReference<>();
        AtomicReference<InputStream> streamRef = new AtomicReference<>();

        Runnable cancelUpstream = () -> {
            cancelled.set(true);
            CompletableFuture<HttpResponse<InputStream>> f = futureRef.getAndSet(null);
            if (f != null) {
                f.cancel(true);
            }
            InputStream s = streamRef.getAndSet(null);
            if (s != null) {
                try {
                    s.close();
                } catch (IOException ignored) {
                    // ignore close errors during cancel
                }
            }
        };
        emitter.onCompletion(cancelUpstream);
        emitter.onTimeout(cancelUpstream);
        emitter.onError(ex -> cancelUpstream.run());

        try {
            emitter.send(SseEmitter.event().name("session")
                    .data(objectMapper.writeValueAsString(Map.of("sessionId", sessionId))));

            String base = properties.getBaseUrl().replaceAll("/+$", "");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("query", query);
            payload.put("kb_ids", kbIds);
            payload.put("strict_mode", strictMode);
            payload.put("top_k", topK);
            payload.put("history", history);
            String body = objectMapper.writeValueAsString(payload);

            long streamTimeoutMs = Math.max(5000L, properties.getStreamTimeoutMs());
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(base + "/internal/chat/stream"))
                    .timeout(Duration.ofMillis(streamTimeoutMs))
                    .header("Content-Type", "application/json")
                    .header(RagInternalAuthFilter.HEADER_SECRET, properties.getInternalSecret().trim())
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            CompletableFuture<HttpResponse<InputStream>> future =
                    httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
            futureRef.set(future);
            if (cancelled.get()) {
                future.cancel(true);
                return;
            }
            HttpResponse<InputStream> response = future.get(streamTimeoutMs, TimeUnit.MILLISECONDS);
            try (InputStream respStream = response.body()) {
                streamRef.set(respStream);
                if (cancelled.get()) {
                    return;
                }
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    String errBody = readBoundedUtf8(respStream, MAX_ERROR_BODY_BYTES);
                    log.warn("RAG 问答服务返回异常 status={} body={}", response.statusCode(), errBody);
                    sendSseErrorAndComplete(emitter, "RAG 问答服务暂时不可用，请稍后再试");
                    return;
                }

                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(respStream, StandardCharsets.UTF_8))) {
                    String currentEvent = "message";
                    StringBuilder dataBuf = new StringBuilder();
                    String line;
                    while (!cancelled.get() && (line = reader.readLine()) != null) {
                        if (line.isEmpty()) {
                            if (!dataBuf.isEmpty()) {
                                String data = dataBuf.toString();
                                dataBuf.setLength(0);
                                if ("citations".equals(currentEvent)) {
                                    citationsJson = data;
                                    retrievalMode = extractModeFromCitations(data, retrievalMode);
                                } else if ("delta".equals(currentEvent)) {
                                    appendBounded(answer, extractDeltaContent(data), MAX_SSE_BUFFER_CHARS);
                                } else if ("done".equals(currentEvent)) {
                                    retrievalMode = extractModeFromDone(data, retrievalMode);
                                    sessionService.appendMessage(sessionId, "assistant",
                                            answer.toString(), citationsJson, retrievalMode);
                                    savedAssistant = true;
                                }
                                emitter.send(SseEmitter.event().name(currentEvent).data(data));
                                currentEvent = "message";
                            }
                            continue;
                        }
                        if (line.startsWith(":")) {
                            continue;
                        }
                        if (line.startsWith("event:")) {
                            currentEvent = line.substring("event:".length()).trim();
                        } else if (line.startsWith("data:")) {
                            String piece = line.substring("data:".length()).trim();
                            if (!dataBuf.isEmpty()) {
                                appendBounded(dataBuf, "\n", MAX_SSE_BUFFER_CHARS);
                            }
                            appendBounded(dataBuf, piece, MAX_SSE_BUFFER_CHARS);
                        }
                    }
                }
            } finally {
                streamRef.set(null);
            }
            if (!savedAssistant && !answer.isEmpty()) {
                sessionService.appendMessage(sessionId, "assistant",
                        answer.toString(), citationsJson, retrievalMode);
            }
            if (!cancelled.get()) {
                emitter.complete();
            }
        } catch (Exception e) {
            if (cancelled.get()) {
                log.debug("客户端已关闭 RAG SSE 连接 sessionId={}", sessionId);
                return;
            }
            log.warn("RAG SSE 代理中断 sessionId={} err={}", sessionId, e.getMessage());
            sendSseErrorAndComplete(emitter, "RAG 服务暂时不可用或响应中断，请稍后再试");
        }
    }

    private static void appendBounded(StringBuilder sb, String text, int maxChars) {
        if (text == null || text.isEmpty() || sb.length() >= maxChars) {
            return;
        }
        int remaining = maxChars - sb.length();
        if (text.length() <= remaining) {
            sb.append(text);
        } else {
            sb.append(text, 0, remaining);
        }
    }

    private static String readBoundedUtf8(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 4096));
        byte[] buf = new byte[4096];
        int remaining = maxBytes;
        int read;
        while (remaining > 0 && (read = in.read(buf, 0, Math.min(buf.length, remaining))) != -1) {
            out.write(buf, 0, read);
            remaining -= read;
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private void sendSseErrorAndComplete(SseEmitter emitter, String message) {
        try {
            emitter.send(SseEmitter.event().name("error")
                    .data(objectMapper.writeValueAsString(Map.of("message", message))));
        } catch (IOException | IllegalStateException ignored) {
            // client closed
        }
        try {
            emitter.complete();
        } catch (IllegalStateException ignored) {
            // already completed
        }
    }

    private String extractDeltaContent(String data) {
        try {
            return objectMapper.readTree(data).path("content").asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private String extractModeFromCitations(String data, String fallback) {
        try {
            JsonNode arr = objectMapper.readTree(data);
            if (arr.isArray() && !arr.isEmpty()) {
                String mode = arr.get(0).path("retrievalMode").asText("");
                if (!mode.isBlank()) {
                    return mode;
                }
            }
        } catch (Exception ignored) {
            // keep fallback
        }
        return fallback;
    }

    private String extractModeFromDone(String data, String fallback) {
        try {
            String mode = objectMapper.readTree(data).path("retrievalMode").asText("");
            return mode.isBlank() ? fallback : mode;
        } catch (Exception e) {
            return fallback;
        }
    }
}
