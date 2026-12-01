package com.yuzhuo.filehub.rag;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuo.filehub.common.LockRegistry;
import com.yuzhuo.filehub.rag.entity.RagOutboxEvent;
import com.yuzhuo.filehub.rag.mapper.RagOutboxEventMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 可靠事件发件箱推送器：将文档绑定/变更/删除事件批量推送给 rag-service，失败时指数退避重试。
 */
@Slf4j
@Service
public class RagOutboxDispatcher {

    private static final int MAX_LOG_BODY_BYTES = 4 * 1024;

    private final RagOutboxEventMapper outboxMapper;
    private final RagProperties properties;
    private final LockRegistry locks;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public RagOutboxDispatcher(RagOutboxEventMapper outboxMapper,
                               RagProperties properties,
                               LockRegistry locks,
                               ObjectMapper objectMapper) {
        this.outboxMapper = outboxMapper;
        this.properties = properties;
        this.locks = locks;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(500, properties.getConnectTimeoutMs())))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Scheduled(fixedDelayString = "${file-hub.rag.dispatch-interval-ms:3000}", initialDelayString = "5000")
    public void scheduledDispatch() {
        try {
            dispatchOnce();
        } catch (RuntimeException e) {
            log.warn("RAG Outbox 定时推送异常：{}", e.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${file-hub.rag.outbox-cleanup-interval-ms:3600000}", initialDelayString = "120000")
    public int cleanupSentOutbox() {
        if (!properties.isEnabled() || properties.getOutboxRetentionDays() <= 0) {
            return 0;
        }
        AtomicInteger removedHolder = new AtomicInteger(0);
        locks.tryWrite("rag:outbox:cleanup", () -> {
            LocalDateTime cutoff = LocalDateTime.now().minusDays(properties.getOutboxRetentionDays());
            int removed = outboxMapper.deleteSentBefore(cutoff);
            if (removed > 0) {
                log.info("清理已送达 RAG Outbox 历史事件 {} 条（早于 {}）", removed, cutoff);
            }
            removedHolder.set(removed);
        });
        return removedHolder.get();
    }

    public int dispatchOnce() {
        if (!properties.isEnabled()
                || !properties.hasValidInternalSecret()
                || properties.getBaseUrl() == null || properties.getBaseUrl().isBlank()) {
            return 0;
        }
        AtomicInteger sentCount = new AtomicInteger(0);
        boolean acquired = locks.tryWrite("rag:outbox:dispatch", () -> {
            LocalDateTime now = LocalDateTime.now();
            List<RagOutboxEvent> due = outboxMapper.findDuePending(now, Math.max(1, properties.getDispatchBatchSize()));
            if (due.isEmpty()) {
                return;
            }
            List<RagOutboxEvent> removals = new ArrayList<>();
            List<RagOutboxEvent> regular = new ArrayList<>();
            for (RagOutboxEvent ev : due) {
                if (isRemovalEvent(ev)) {
                    removals.add(ev);
                } else {
                    regular.add(ev);
                }
            }
            int totalSent = 0;
            if (!removals.isEmpty()) {
                // 删除事件必须与检索/问答前的排空共享同一把锁，并以 sync=true 等 Python 清理落盘后再标记 SENT
                List<Long> removalIds = removals.stream().map(RagOutboxEvent::getId).toList();
                totalSent += locks.write("rag:outbox:flush-removals", () -> {
                    List<RagOutboxEvent> stillPending = outboxMapper.selectBatchIds(removalIds).stream()
                            .filter(ev -> RagOutboxEvent.DELIVERY_PENDING.equals(ev.getDeliveryStatus()))
                            .toList();
                    return sendSubBatch(stillPending, true, LocalDateTime.now());
                });
            }
            if (!regular.isEmpty()) {
                totalSent += sendSubBatch(regular, false, now);
            }
            sentCount.set(totalSent);
        });
        if (!acquired) {
            log.debug("RAG Outbox 推送锁被占用，跳过本轮调度");
        }
        return sentCount.get();
    }

    /**
     * 在检索或问答前同步排空目标知识库尚未送达的文档/空间删除事件，
     * 避免关闭 RAG 期间删除的文档在重新启用后仍从旧索引中被检索到。
     */
    public boolean flushPendingRemovals(List<String> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return true;
        }
        if (outboxMapper.findPendingRemovalsByKbIds(kbIds, 1).isEmpty()) {
            return true;
        }
        if (!properties.isEnabled()
                || !properties.hasValidInternalSecret()
                || properties.getBaseUrl() == null || properties.getBaseUrl().isBlank()) {
            return false;
        }
        return locks.write("rag:outbox:flush-removals", () -> {
            int batchSize = Math.max(1, properties.getDispatchBatchSize());
            for (int round = 0; round < 10; round++) {
                List<RagOutboxEvent> pending = outboxMapper.findPendingRemovalsByKbIds(kbIds, batchSize);
                if (pending.isEmpty()) {
                    return true;
                }
                List<Map<String, Object>> batch = new ArrayList<>(pending.size());
                for (RagOutboxEvent ev : pending) {
                    batch.add(toEventMap(ev));
                }
                if (!postEvents(batch, true)) {
                    return false;
                }
                List<Long> ids = pending.stream().map(RagOutboxEvent::getId).toList();
                outboxMapper.markSentByIds(ids, LocalDateTime.now());
            }
            return outboxMapper.findPendingRemovalsByKbIds(kbIds, 1).isEmpty();
        });
    }

    private int sendSubBatch(List<RagOutboxEvent> subDue, boolean sync, LocalDateTime now) {
        if (subDue.isEmpty()) {
            return 0;
        }
        List<Map<String, Object>> batch = new ArrayList<>(subDue.size());
        for (RagOutboxEvent ev : subDue) {
            batch.add(toEventMap(ev));
        }
        if (postEvents(batch, sync)) {
            List<Long> ids = subDue.stream().map(RagOutboxEvent::getId).toList();
            outboxMapper.markSentByIds(ids, now);
            return subDue.size();
        }
        // 批量失败且多于 1 条时降级为逐条推送，隔离单条毒丸事件，避免连坐整批正常事件
        if (subDue.size() > 1) {
            List<Long> sentIds = new ArrayList<>();
            for (int i = 0; i < subDue.size(); i++) {
                RagOutboxEvent ev = subDue.get(i);
                if (postEvents(List.of(batch.get(i)), sync)) {
                    sentIds.add(ev.getId());
                } else {
                    markRetryOrFailed(ev, now);
                }
            }
            if (!sentIds.isEmpty()) {
                outboxMapper.markSentByIds(sentIds, now);
                return sentIds.size();
            }
            return 0;
        }
        markRetryOrFailed(subDue.get(0), now);
        return 0;
    }

    private static boolean isRemovalEvent(RagOutboxEvent ev) {
        if (ev == null || ev.getEventType() == null) {
            return false;
        }
        return RagOutboxEvent.TYPE_BINDING_REMOVE.equals(ev.getEventType())
                || RagOutboxEvent.TYPE_KB_DELETED.equals(ev.getEventType());
    }

    private Map<String, Object> toEventMap(RagOutboxEvent ev) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", ev.getId());
        item.put("eventType", ev.getEventType());
        item.put("kbId", ev.getKbId());
        item.put("fileId", ev.getFileId());
        item.put("fileHash", ev.getFileHash());
        item.put("payload", parsePayload(ev.getPayload()));
        return item;
    }

    private void markRetryOrFailed(RagOutboxEvent ev, LocalDateTime now) {
        int retries = (ev.getRetryCount() == null ? 0 : ev.getRetryCount()) + 1;
        ev.setRetryCount(retries);
        if (retries >= properties.getMaxRetries()) {
            ev.setDeliveryStatus(RagOutboxEvent.DELIVERY_FAILED);
            log.error("RAG Outbox 事件达到最大重试次数({})，进入死信状态：id={} type={} kbId={} fileId={}",
                    properties.getMaxRetries(), ev.getId(), ev.getEventType(), ev.getKbId(), ev.getFileId());
        } else {
            long backoffSec = Math.min(300L, 10L * (1L << Math.min(5, retries - 1)));
            ev.setNextRetryAt(now.plusSeconds(backoffSec));
        }
        outboxMapper.updateById(ev);
    }

    private boolean postEvents(List<Map<String, Object>> events) {
        return postEvents(events, false);
    }

    private boolean postEvents(List<Map<String, Object>> events, boolean sync) {
        try {
            String base = properties.getBaseUrl().replaceAll("/+$", "");
            String endpoint = base + "/internal/events" + (sync ? "?sync=true" : "");
            String body = objectMapper.writeValueAsString(Map.of("events", events));
            long timeoutMs = sync
                    ? Math.min(5000L, Math.max(1000L, properties.getReadTimeoutMs()))
                    : Math.max(1000L, properties.getReadTimeoutMs());
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json")
                    .header(RagInternalAuthFilter.HEADER_SECRET, properties.getInternalSecret().trim())
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream respBody = response.body()) {
                if (response.statusCode() >= 200 && response.statusCode() < 300) {
                    return true;
                }
                String errText = readBoundedUtf8(respBody, MAX_LOG_BODY_BYTES);
                log.warn("推送 RAG 事件失败 status={} body={}", response.statusCode(), errText);
                return false;
            }
        } catch (Exception e) {
            log.debug("rag-service 暂不可达，事件保留待重试：{}", e.getMessage());
            return false;
        }
    }

    private static String readBoundedUtf8(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 1024));
        byte[] buf = new byte[1024];
        int remaining = maxBytes;
        int read;
        while (remaining > 0 && (read = in.read(buf, 0, Math.min(buf.length, remaining))) != -1) {
            out.write(buf, 0, read);
            remaining -= read;
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private Map<String, Object> parsePayload(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }
}
