package com.yuzhuo.filehub.controller;

import com.yuzhuo.filehub.auth.AuthProperties;
import com.yuzhuo.filehub.auth.DownloadTicketService;
import com.yuzhuo.filehub.config.ShareProperties;
import com.yuzhuo.filehub.common.Result;
import com.yuzhuo.filehub.dto.ShareMetaResponse;
import com.yuzhuo.filehub.dto.ShareVerifyRequest;
import com.yuzhuo.filehub.dto.ShareVerifyResponse;
import com.yuzhuo.filehub.service.ShareService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

/**
 * 通过分享链接提取文件。联机部署可要求登录并将票据绑定到领取会话。
 * 查询状态不泄露文件名；校验提取码成功后才返回文件信息与短期票据。
 */
@RestController
@RequestMapping("/api/public/share")
@RequiredArgsConstructor
@Tag(name = "分享提取", description = "链接状态 / 提取码校验")
public class PublicShareController {

    private final ShareService shareService;
    private final ShareProperties properties;
    private final AuthProperties authProperties;

    @GetMapping("/{token}")
    public Result<ShareMetaResponse> meta(@PathVariable String token) {
        return Result.ok(shareService.meta(token));
    }

    @PostMapping("/{token}/verify")
    public Result<ShareVerifyResponse> verify(@PathVariable String token,
                                              @Valid @RequestBody ShareVerifyRequest request,
                                              HttpServletRequest http, HttpServletResponse response) {
        String binding = properties.isRequireAuth()
                ? DownloadTicketService.shareBinding(http.getHeader(HttpHeaders.AUTHORIZATION)) : null;
        ShareVerifyResponse verified = shareService.verify(token, request.code(), binding);
        if (binding != null) {
            ResponseCookie cookie = ResponseCookie.from(DownloadTicketService.SHARE_COOKIE, binding)
                    .path("/api/file/").httpOnly(true).sameSite("Strict")
                    .secure(http.isSecure() || "https".equalsIgnoreCase(http.getHeader("X-Forwarded-Proto"))
                            || (http.getHeader("Origin") != null && http.getHeader("Origin").startsWith("https://")))
                    .maxAge(Duration.ofMinutes(Math.max(1, authProperties.getTicketTtlMinutes()))).build();
            response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        }
        return Result.ok(verified);
    }
}
