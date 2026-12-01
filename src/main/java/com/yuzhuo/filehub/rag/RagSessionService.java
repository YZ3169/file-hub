package com.yuzhuo.filehub.rag;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuo.filehub.auth.AuthException;
import com.yuzhuo.filehub.auth.UserPrincipal;
import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.rag.dto.RagMessageVO;
import com.yuzhuo.filehub.rag.dto.RagSearchHitVO;
import com.yuzhuo.filehub.rag.dto.RagSessionVO;
import com.yuzhuo.filehub.rag.entity.RagMessage;
import com.yuzhuo.filehub.rag.entity.RagSession;
import com.yuzhuo.filehub.rag.mapper.RagMessageMapper;
import com.yuzhuo.filehub.rag.mapper.RagSessionMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 多轮问答会话与消息历史持久化服务。
 */
@Service
@RequiredArgsConstructor
public class RagSessionService {

    private final RagSessionMapper sessionMapper;
    private final RagMessageMapper messageMapper;
    private final KbSpaceService spaceService;
    private final ObjectMapper objectMapper;

    public List<RagSessionVO> listSessions(UserPrincipal user) {
        List<RagSession> list = sessionMapper.listByUserId(user.id());
        List<RagSessionVO> result = new ArrayList<>(list.size());
        for (RagSession s : list) {
            result.add(toVO(s));
        }
        return result;
    }

    public RagSessionVO createSession(String title, List<String> kbIds, boolean strictMode, UserPrincipal user) {
        List<String> authorized = spaceService.resolveAuthorizedKbIds(kbIds, user);
        LocalDateTime now = LocalDateTime.now();
        RagSession session = new RagSession();
        session.setSessionId(UUID.randomUUID().toString());
        session.setUserId(user.id());
        session.setTitle(normalizeTitle(title, "新对话"));
        session.setKbIdsJson(toJson(authorized));
        session.setStrictMode(1);
        session.setCreateTime(now);
        session.setUpdateTime(now);
        sessionMapper.insert(session);
        return toVO(session);
    }

    public RagSessionVO ensureSession(String sessionId, UserPrincipal user, List<String> kbIds,
                                      boolean strictMode, String firstQuery) {
        if (sessionId == null || sessionId.isBlank()) {
            return createSession(normalizeTitle(firstQuery, "新对话"), kbIds, true, user);
        }
        RagSession existing = requireOwnedSession(sessionId, user);
        existing.setKbIdsJson(toJson(kbIds));
        existing.setStrictMode(1);
        existing.setUpdateTime(LocalDateTime.now());
        sessionMapper.updateById(existing);
        return toVO(existing);
    }

    public List<RagMessageVO> listMessages(String sessionId, UserPrincipal user) {
        requireOwnedSession(sessionId, user);
        List<RagMessage> messages = messageMapper.listBySessionId(sessionId);
        List<RagMessageVO> result = new ArrayList<>(messages.size());
        for (RagMessage m : messages) {
            result.add(new RagMessageVO(
                    m.getId(),
                    m.getSessionId(),
                    m.getRole(),
                    m.getContent(),
                    parseCitations(m.getCitationsJson()),
                    m.getRetrievalMode(),
                    m.getCreateTime()));
        }
        return result;
    }

    public List<Map<String, String>> listRecentHistory(String sessionId, UserPrincipal user, int limit) {
        requireOwnedSession(sessionId, user);
        int safeLimit = Math.max(1, Math.min(50, limit));
        List<RagMessage> desc = messageMapper.listRecentBySessionId(sessionId, safeLimit);
        List<Map<String, String>> history = new ArrayList<>(desc.size());
        for (int i = desc.size() - 1; i >= 0; i--) {
            RagMessage m = desc.get(i);
            history.add(Map.of(
                    "role", m.getRole() == null ? "" : m.getRole(),
                    "content", m.getContent() == null ? "" : m.getContent()));
        }
        return history;
    }

    public void appendMessage(String sessionId, String role, String content,
                              String citationsJson, String retrievalMode) {
        LocalDateTime now = LocalDateTime.now();
        RagMessage msg = new RagMessage();
        msg.setSessionId(sessionId);
        msg.setRole(role);
        msg.setContent(content == null ? "" : content);
        msg.setCitationsJson(citationsJson);
        msg.setRetrievalMode(retrievalMode);
        msg.setCreateTime(now);
        messageMapper.insert(msg);

        RagSession session = sessionMapper.findBySessionId(sessionId);
        if (session != null) {
            session.setUpdateTime(now);
            sessionMapper.updateById(session);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteSession(String sessionId, UserPrincipal user) {
        requireOwnedSession(sessionId, user);
        messageMapper.deleteBySessionId(sessionId);
        sessionMapper.deleteBySessionAndUser(sessionId, user.id());
    }

    public RagSession requireOwnedSession(String sessionId, UserPrincipal user) {
        RagSession session = sessionMapper.findBySessionId(sessionId);
        if (session == null) {
            throw new BizException(43011, "问答会话不存在：" + sessionId);
        }
        if (!session.getUserId().equals(user.id())) {
            throw AuthException.forbidden("无权访问该问答会话");
        }
        return session;
    }

    private RagSessionVO toVO(RagSession s) {
        return new RagSessionVO(
                s.getSessionId(),
                s.getTitle(),
                parseKbIds(s.getKbIdsJson()),
                true,
                s.getCreateTime(),
                s.getUpdateTime());
    }

    private List<String> parseKbIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<RagSearchHitVO> parseCitations(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("序列化 JSON 失败", e);
        }
    }

    private static String normalizeTitle(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String trimmed = raw.trim().replaceAll("\\s+", " ");
        return trimmed.length() > 40 ? trimmed.substring(0, 40) + "…" : trimmed;
    }
}
