package com.yuzhuo.filehub.rag;

import com.yuzhuo.filehub.auth.LocalRateLimiter;
import com.yuzhuo.filehub.auth.RateLimitProperties;
import com.yuzhuo.filehub.auth.RateLimiter;
import com.yuzhuo.filehub.auth.SecurityJsonWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 保护 {@code /api/internal/rag/**} 仅限配置了共享密钥的 rag-service 访问。
 *
 * <p>密钥未配置或 RAG 功能未开启时一律拒绝，防止匿名进程直接拉取全站文件；
 * 对连续密钥错误按 IP 限流防爆破。</p>
 */
@Component
@RequiredArgsConstructor
public class RagInternalAuthFilter extends OncePerRequestFilter {

    public static final String HEADER_SECRET = "X-Rag-Internal-Secret";
    static final int AUTH_FAIL_LIMIT_PER_MINUTE = 20;
    private static final long AUTH_FAIL_WINDOW_SECONDS = 60L;

    private final RagProperties properties;
    private final SecurityJsonWriter writer;

    private RateLimiter rateLimiter;
    private RateLimitProperties rateLimitProperties;
    private final RateLimiter fallbackRateLimiter = new LocalRateLimiter();
    private final ConcurrentHashMap<String, Instant> lockedIps = new ConcurrentHashMap<>();

    @Autowired(required = false)
    public void setRateLimiter(RateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
    }

    @Autowired(required = false)
    public void setRateLimitProperties(RateLimitProperties rateLimitProperties) {
        this.rateLimitProperties = rateLimitProperties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (!(path.equals("/api/internal/rag") || path.startsWith("/api/internal/rag/"))) {
            filterChain.doFilter(request, response);
            return;
        }
        String ip = clientIp(request);
        if (isIpLocked(ip, response)) {
            return;
        }
        if (!properties.isEnabled()) {
            writer.forbidden(response, "RAG 知识库功能未启用");
            return;
        }
        if (!properties.hasValidInternalSecret()) {
            writer.forbidden(response, "服务端未配置有效的 RAG 内部通信密钥");
            return;
        }
        String expected = properties.getInternalSecret().trim();
        String provided = request.getHeader(HEADER_SECRET);
        if (provided == null || provided.isBlank()
                || !MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.UTF_8),
                        provided.getBytes(StandardCharsets.UTF_8))) {
            RateLimiter limiter = rateLimiter != null ? rateLimiter : fallbackRateLimiter;
            RateLimiter.Decision decision = limiter.tryAcquire(
                    "rag-internal-auth-fail:ip:" + ip, AUTH_FAIL_LIMIT_PER_MINUTE, AUTH_FAIL_WINDOW_SECONDS);
            if (!decision.allowed()) {
                lockIp(ip, decision.retryAfterSeconds());
                writer.rateLimited(response, decision.retryAfterSeconds());
                return;
            }
            writer.unauthorized(response, "RAG 内部通信密钥无效");
            return;
        }
        filterChain.doFilter(request, response);
    }

    private boolean isIpLocked(String ip, HttpServletResponse response) throws IOException {
        Instant until = lockedIps.get(ip);
        if (until == null) {
            return false;
        }
        long remaining = Duration.between(Instant.now(), until).getSeconds();
        if (remaining <= 0) {
            lockedIps.remove(ip, until);
            return false;
        }
        writer.rateLimited(response, remaining);
        return true;
    }

    private void lockIp(String ip, long retryAfterSeconds) {
        if (lockedIps.size() > 1024) {
            Instant now = Instant.now();
            lockedIps.entrySet().removeIf(e -> !e.getValue().isAfter(now));
        }
        lockedIps.put(ip, Instant.now().plusSeconds(Math.max(1L, retryAfterSeconds)));
    }

    private String clientIp(HttpServletRequest request) {
        if (rateLimitProperties != null && rateLimitProperties.isTrustForwardedHeaders()) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                int comma = forwarded.indexOf(',');
                String first = comma >= 0 ? forwarded.substring(0, comma) : forwarded;
                if (!first.isBlank()) {
                    return first.trim();
                }
            }
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }
}
