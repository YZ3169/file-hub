package com.yuzhuo.filehub.desktop;

import com.yuzhuo.filehub.auth.UserPrincipal;
import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.common.Result;
import com.yuzhuo.filehub.desktop.DesktopSyncService.FolderGrantVO;
import com.yuzhuo.filehub.desktop.DesktopSyncService.SyncRule;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

@RestController
@RequestMapping("/api/desktop/sync")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "file-hub.desktop", havingValue = "true")
public class DesktopSyncController {

    private final DesktopSyncService syncService;

    public record CreateSyncRequest(
            @NotBlank(message = "请先通过系统目录选择器授权本地目录") String grantId,
            String targetDir) {
    }

    public record ShellGrantRequest(@NotBlank String localDir) {
    }

    public record ToggleSyncRequest(@NotNull Boolean enabled, String grantId) {
    }

    public record AuthorizeSyncRequest(@NotBlank(message = "请先通过系统目录选择器确认授权目录") String grantId) {
    }

    @GetMapping
    public Result<List<SyncRule>> list(@AuthenticationPrincipal UserPrincipal user) {
        return Result.ok(syncService.listRules(user));
    }

    @PostMapping
    public Result<SyncRule> create(@Valid @RequestBody CreateSyncRequest req,
                                   @AuthenticationPrincipal UserPrincipal user) {
        return Result.ok(syncService.addRule(req.grantId(), req.targetDir(), user));
    }

    /** 浏览器模式下由服务端在本机图形界面弹出原生目录选择器并签发一次性 grantId */
    @PostMapping("/pick")
    public Result<FolderGrantVO> pick(@AuthenticationPrincipal UserPrincipal user,
                                      HttpServletRequest httpRequest) {
        if (!isLoopback(httpRequest.getRemoteAddr())) {
            throw new BizException(40003, "仅允许本机请求打开系统目录选择器");
        }
        return Result.ok(syncService.pickDirectoryWithNativeDialog(user));
    }

    /** 供本机 WinForms/WebView2 外壳在操作者确认原生目录选择器后换取一次性 grantId */
    @PostMapping("/shell-grant")
    public ResponseEntity<Result<FolderGrantVO>> shellGrant(
            @RequestHeader(value = "X-Desktop-Shell-Secret", required = false) String secret,
            @Valid @RequestBody ShellGrantRequest req,
            HttpServletRequest httpRequest) {
        if (!isLoopback(httpRequest.getRemoteAddr()) || !syncService.verifyShellSecret(secret)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Result.fail(40003, "仅允许本机桌面外壳授权同步目录"));
        }
        return ResponseEntity.ok(Result.ok(syncService.authorizeDirectory(req.localDir(), null)));
    }

    @PutMapping("/{id}/toggle")
    public Result<SyncRule> toggle(@PathVariable String id,
                                   @Valid @RequestBody ToggleSyncRequest req,
                                   @AuthenticationPrincipal UserPrincipal user) {
        return Result.ok(syncService.toggleRule(id, req.enabled(), req.grantId(), user));
    }

    /** 为升级前遗留的旧同步规则补充本机目录选择器授权确认并恢复 */
    @PostMapping("/{id}/authorize")
    public Result<SyncRule> authorize(@PathVariable String id,
                                      @Valid @RequestBody AuthorizeSyncRequest req,
                                      @AuthenticationPrincipal UserPrincipal user) {
        return Result.ok(syncService.authorizeRule(id, req.grantId(), user));
    }

    @PostMapping("/{id}/run")
    public Result<SyncRule> runNow(@PathVariable String id,
                                   @AuthenticationPrincipal UserPrincipal user) {
        return Result.ok(syncService.runNow(id, user));
    }

    @DeleteMapping("/{id}")
    public Result<Void> remove(@PathVariable String id,
                               @AuthenticationPrincipal UserPrincipal user) {
        syncService.removeRule(id, user);
        return Result.ok();
    }

    private static boolean isLoopback(String addr) {
        if (addr == null || addr.isBlank()) {
            return false;
        }
        if ("127.0.0.1".equals(addr) || "::1".equals(addr) || "0:0:0:0:0:0:0:1".equals(addr)) {
            return true;
        }
        try {
            return InetAddress.getByName(addr).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
