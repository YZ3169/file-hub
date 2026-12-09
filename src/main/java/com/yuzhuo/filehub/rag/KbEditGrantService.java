package com.yuzhuo.filehub.rag;

import com.yuzhuo.filehub.auth.AuthException;
import com.yuzhuo.filehub.auth.UserPrincipal;
import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.common.LockRegistry;
import com.yuzhuo.filehub.dto.FileVO;
import com.yuzhuo.filehub.entity.FileInfo;
import com.yuzhuo.filehub.entity.UserAccount;
import com.yuzhuo.filehub.mapper.UserAccountMapper;
import com.yuzhuo.filehub.rag.dto.BindFilesRequest;
import com.yuzhuo.filehub.rag.dto.CreateEditGrantRequest;
import com.yuzhuo.filehub.rag.dto.EditGrantRequest;
import com.yuzhuo.filehub.rag.dto.KbEditGrantVO;
import com.yuzhuo.filehub.rag.entity.KbEditGrant;
import com.yuzhuo.filehub.rag.entity.KbFileBinding;
import com.yuzhuo.filehub.rag.entity.KbMember;
import com.yuzhuo.filehub.rag.entity.KbSpace;
import com.yuzhuo.filehub.rag.mapper.KbEditGrantMapper;
import com.yuzhuo.filehub.service.FileStorageService;
import com.yuzhuo.filehub.util.PathUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 团队知识库文件主动授权编辑服务（默认只读，支持成员发起申请由所有者审批，也支持所有者主动授权/随时撤销）。
 */
@Service
@RequiredArgsConstructor
public class KbEditGrantService {

    private final KbSpaceService spaceService;
    private final KbBindingService bindingService;
    private final KbEditGrantMapper grantMapper;
    private final UserAccountMapper userMapper;
    private final FileStorageService fileStorageService;
    private final LockRegistry locks;
    private final RagProperties properties;

    public KbEditGrantVO requestEdit(String kbId, String fileId, EditGrantRequest req, UserPrincipal requester) {
        spaceService.requireMember(kbId, requester, KbMember.ROLE_VIEWER);
        KbFileBinding binding = bindingService.requireActiveBinding(kbId, fileId);
        if (binding.getOwnerId().equals(requester.id())) {
            throw new BizException(43006, "你是该文件的所有者，无需申请编辑权限");
        }
        LocalDateTime requestedExpiresAt = req != null ? req.expiresAt() : null;
        return locks.write(grantLockKey(kbId, fileId, requester.id()), () -> {
            LocalDateTime now = LocalDateTime.now();
            validateExpiresAt(requestedExpiresAt, now);
            if (hasValidGrant(kbId, fileId, requester.id(), now)) {
                throw new BizException(43007, "你已拥有该文件的有效编辑权限");
            }
            KbEditGrant pending = grantMapper.findPendingForUser(kbId, fileId, requester.id());
            if (pending != null) {
                return toVO(pending);
            }
            KbEditGrant grant = new KbEditGrant();
            grant.setKbId(kbId);
            grant.setFileId(fileId);
            grant.setOwnerId(binding.getOwnerId());
            grant.setGranteeUserId(requester.id());
            grant.setInitiatedBy(KbEditGrant.INIT_REQUESTER);
            grant.setStatus(KbEditGrant.STATUS_PENDING);
            grant.setReason(req != null && req.reason() != null ? req.reason().trim() : "");
            grant.setExpiresAt(requestedExpiresAt);
            grant.setCreateTime(now);
            grant.setUpdateTime(now);
            grantMapper.insert(grant);
            return toVO(grant);
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public KbEditGrantVO grantEdit(String kbId, String fileId, CreateEditGrantRequest req, UserPrincipal owner) {
        spaceService.requireMember(kbId, owner, KbMember.ROLE_VIEWER);
        KbFileBinding binding = bindingService.requireActiveBinding(kbId, fileId);
        if (!binding.getOwnerId().equals(owner.id()) && !owner.isAdmin()) {
            throw AuthException.forbidden("只有文件所有者可以主动授予编辑权限");
        }
        UserAccount target = userMapper.findByUsername(req.username().trim());
        if (target == null || !target.isActive()) {
            throw new BizException(10005, "被授权用户不存在或已禁用：" + req.username());
        }
        if (target.getId().equals(binding.getOwnerId())) {
            throw new BizException(43006, "文件所有者默认拥有编辑权限");
        }
        // 确保目标用户也是该知识库成员
        spaceService.requireMember(kbId, UserPrincipal.from(target), KbMember.ROLE_VIEWER);

        return locks.write(grantLockKey(kbId, fileId, target.getId()), () -> {
            LocalDateTime now = LocalDateTime.now();
            validateExpiresAt(req.expiresAt(), now);

            // 统一撤销该用户在该文件上的所有旧 APPROVED 记录，避免残留多条有效记录导致撤销或缩短过期时间被绕过
            revokeAllApproved(kbId, fileId, target.getId(), owner.id(), now);

            KbEditGrant pending = grantMapper.findPendingForUser(kbId, fileId, target.getId());
            if (pending != null) {
                pending.setStatus(KbEditGrant.STATUS_APPROVED);
                pending.setReason(req.reason() == null ? pending.getReason() : req.reason().trim());
                pending.setExpiresAt(req.expiresAt());
                pending.setDecidedBy(owner.id());
                pending.setDecidedAt(now);
                pending.setUpdateTime(now);
                grantMapper.updateById(pending);
                return toVO(pending);
            }

            KbEditGrant grant = new KbEditGrant();
            grant.setKbId(kbId);
            grant.setFileId(fileId);
            grant.setOwnerId(binding.getOwnerId());
            grant.setGranteeUserId(target.getId());
            grant.setInitiatedBy(KbEditGrant.INIT_OWNER);
            grant.setStatus(KbEditGrant.STATUS_APPROVED);
            grant.setReason(req.reason() == null ? "" : req.reason().trim());
            grant.setExpiresAt(req.expiresAt());
            grant.setDecidedBy(owner.id());
            grant.setDecidedAt(now);
            grant.setCreateTime(now);
            grant.setUpdateTime(now);
            grantMapper.insert(grant);
            return toVO(grant);
        });
    }

    public List<KbEditGrantVO> listPendingForOwner(UserPrincipal owner) {
        List<KbEditGrant> list = grantMapper.listPendingByOwner(owner.id());
        return toVOs(list);
    }

    public long countPendingForOwner(UserPrincipal owner) {
        return owner == null ? 0L : grantMapper.countPendingByOwner(owner.id());
    }

    public List<KbEditGrantVO> listGrantsForFile(String kbId, String fileId, UserPrincipal user) {
        spaceService.requireMember(kbId, user, KbMember.ROLE_VIEWER);
        KbFileBinding binding = bindingService.requireActiveBinding(kbId, fileId);
        boolean isOwnerOrAdmin = binding.getOwnerId().equals(user.id()) || user.isAdmin();
        List<KbEditGrant> list = grantMapper.listByKbAndFile(kbId, fileId);
        List<KbEditGrant> visible = new ArrayList<>(list.size());
        for (KbEditGrant g : list) {
            if (isOwnerOrAdmin || g.getGranteeUserId().equals(user.id())) {
                visible.add(g);
            }
        }
        return toVOs(visible);
    }

    @Transactional(rollbackFor = Exception.class)
    public KbEditGrantVO decideGrant(Long grantId, boolean approve, UserPrincipal owner) {
        KbEditGrant initial = grantMapper.selectById(grantId);
        if (initial == null) {
            throw new BizException(10005, "授权记录不存在：" + grantId);
        }
        if (!initial.getOwnerId().equals(owner.id()) && !owner.isAdmin()) {
            throw AuthException.forbidden("只有文件所有者可以审批该编辑权限申请");
        }
        return locks.write(grantLockKey(initial.getKbId(), initial.getFileId(), initial.getGranteeUserId()), () -> {
            KbEditGrant grant = grantMapper.selectById(grantId);
            if (grant == null) {
                throw new BizException(10005, "授权记录不存在：" + grantId);
            }
            if (!KbEditGrant.STATUS_PENDING.equals(grant.getStatus())) {
                throw new BizException(43008, "该申请已处理，当前状态为 " + grant.getStatus());
            }
            LocalDateTime now = LocalDateTime.now();
            if (approve) {
                validateExpiresAt(grant.getExpiresAt(), now);
                revokeAllApproved(grant.getKbId(), grant.getFileId(), grant.getGranteeUserId(), owner.id(), now);
            }
            grant.setStatus(approve ? KbEditGrant.STATUS_APPROVED : KbEditGrant.STATUS_REJECTED);
            grant.setDecidedBy(owner.id());
            grant.setDecidedAt(now);
            grant.setUpdateTime(now);
            grantMapper.updateById(grant);
            return toVO(grant);
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public void revokeGrant(Long grantId, UserPrincipal actor) {
        KbEditGrant initial = grantMapper.selectById(grantId);
        if (initial == null) {
            return;
        }
        boolean isOwner = initial.getOwnerId().equals(actor.id());
        boolean isKbAdmin = false;
        if (!isOwner && !actor.isAdmin()) {
            try {
                spaceService.requireMember(initial.getKbId(), actor, KbMember.ROLE_ADMIN);
                isKbAdmin = true;
            } catch (RuntimeException ignored) {
                isKbAdmin = false;
            }
        }
        if (!isOwner && !isKbAdmin && !actor.isAdmin()) {
            throw AuthException.forbidden("无权撤销该编辑授权");
        }
        locks.writeVoid(grantLockKey(initial.getKbId(), initial.getFileId(), initial.getGranteeUserId()), () -> {
            KbEditGrant grant = grantMapper.selectById(grantId);
            if (grant == null) {
                return;
            }
            LocalDateTime now = LocalDateTime.now();
            grant.setStatus(KbEditGrant.STATUS_REVOKED);
            grant.setDecidedBy(actor.id());
            grant.setDecidedAt(now);
            grant.setUpdateTime(now);
            grantMapper.updateById(grant);
            // 一并撤销同一 (kbId, fileId, granteeUserId) 下任何残留的 APPROVED 记录，确保撤销立即彻底生效
            revokeAllApproved(grant.getKbId(), grant.getFileId(), grant.getGranteeUserId(), actor.id(), now);
        });
    }

    public boolean canEditFile(String kbId, String fileId, UserPrincipal user) {
        if (user == null) {
            return false;
        }
        spaceService.requireMember(kbId, user, KbMember.ROLE_VIEWER);
        KbFileBinding binding = bindingService.requireActiveBinding(kbId, fileId);
        if (binding.getOwnerId().equals(user.id())) {
            return true;
        }
        return hasValidGrant(kbId, fileId, user.id(), LocalDateTime.now());
    }

    public FileVO overwriteFile(String kbId, String fileId, InputStream content, long contentLength, UserPrincipal user) {
        return overwriteFile(kbId, fileId, content, contentLength, null, user);
    }

    public FileVO overwriteFile(String kbId, String fileId, InputStream content, long contentLength,
                                String expectedFileHash, UserPrincipal user) {
        requireCanEdit(kbId, fileId, user);
        if (contentLength == 0) {
            throw new BizException(43013, "空文件不参与知识库索引，拒绝覆盖上传");
        }
        if (contentLength > properties.getMaxIndexFileBytes()) {
            throw new BizException(43014, "覆盖文件大小超过知识库索引上限，拒绝覆盖上传");
        }
        return fileStorageService.overwriteContentInPlace(
                fileId, content, user, expectedFileHash,
                () -> requireCanEdit(kbId, fileId, user),
                properties.getMaxIndexFileBytes(),
                true);
    }

    public FileVO saveText(String kbId, String fileId, String text, UserPrincipal user) {
        return saveText(kbId, fileId, text, null, user);
    }

    public FileVO saveText(String kbId, String fileId, String text, String expectedFileHash, UserPrincipal user) {
        requireCanEdit(kbId, fileId, user);
        FileInfo info = fileStorageService.findDoneUnchecked(fileId);
        if (info == null) {
            throw new BizException(10005, "文件不存在或状态不可编辑");
        }
        if (!properties.isTextEditable(info.getFileName())) {
            throw new BizException(43009, "该文件格式不支持在线文本编辑，请使用上传新版本覆盖");
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > properties.getMaxTextEditBytes()) {
            throw new BizException(43010, "在线文本内容超过允许编辑的大小上限");
        }
        return fileStorageService.overwriteContentInPlace(
                fileId, new ByteArrayInputStream(bytes), user, expectedFileHash,
                () -> requireCanEdit(kbId, fileId, user));
    }

    /**
     * 在知识库内直接新建文本文档：先落盘到当前用户的「我的文件」，再绑定到目标知识库并触发索引。
     * 注意不能加外层 @Transactional，避免包裹 FileStorageService 内部的分布式锁。
     */
    public FileVO createTextFile(String kbId, String fileName, String dir, String content,
                                 boolean overwrite, UserPrincipal user) {
        spaceService.requireMember(kbId, user, KbMember.ROLE_EDITOR);
        String cleanName = PathUtil.requireSafeName(fileName);
        if (!properties.isTextEditable(cleanName)) {
            throw new BizException(43009, "该文件格式不支持知识库在线新建，请使用 Markdown、TXT 或代码类扩展名");
        }
        String text = content == null ? "" : content;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0) {
            throw new BizException(43013, "空文档不参与知识库索引，请先输入内容再保存");
        }
        long maxBytes = Math.min(properties.getMaxTextEditBytes(), properties.getMaxIndexFileBytes());
        if (bytes.length > maxBytes) {
            throw new BizException(43010, "在线文档内容超过允许编辑的大小上限");
        }
        FileVO created = fileStorageService.createTextFile(cleanName, dir, text, overwrite, user);
        Map<String, Integer> bindResult = bindingService.bindFiles(
                kbId, new BindFilesRequest(List.of(created.fileId()), null), user);
        if (bindResult.getOrDefault("bound", 0) <= 0) {
            throw new BizException(43015, "文档已保存到文件库，但绑定到知识库失败，请检查文件格式与内容");
        }
        return created;
    }

    private void requireCanEdit(String kbId, String fileId, UserPrincipal user) {
        if (!canEditFile(kbId, fileId, user)) {
            throw AuthException.forbidden("当前文档为只读模式，请先向文件所有者申请或获授编辑权限");
        }
    }

    private void revokeAllApproved(String kbId, String fileId, Long granteeUserId, Long actorId, LocalDateTime now) {
        for (KbEditGrant old : grantMapper.findApprovedForUser(kbId, fileId, granteeUserId)) {
            old.setStatus(KbEditGrant.STATUS_REVOKED);
            old.setDecidedBy(actorId);
            old.setDecidedAt(now);
            old.setUpdateTime(now);
            grantMapper.updateById(old);
        }
    }

    private static void validateExpiresAt(LocalDateTime expiresAt, LocalDateTime now) {
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            throw new BizException(10001, "授权过期时间必须晚于当前时间");
        }
    }

    private static String grantLockKey(String kbId, String fileId, Long granteeUserId) {
        return "kb:grant:" + kbId + ":" + fileId + ":" + granteeUserId;
    }

    private boolean hasValidGrant(String kbId, String fileId, Long userId, LocalDateTime now) {
        for (KbEditGrant g : grantMapper.findApprovedForUser(kbId, fileId, userId)) {
            if (g.getExpiresAt() == null || g.getExpiresAt().isAfter(now)) {
                return true;
            }
        }
        return false;
    }

    private List<KbEditGrantVO> toVOs(List<KbEditGrant> grants) {
        if (grants == null || grants.isEmpty()) {
            return List.of();
        }
        Set<Long> userIds = new LinkedHashSet<>();
        Set<String> kbIds = new LinkedHashSet<>();
        Set<String> fileIds = new LinkedHashSet<>();
        for (KbEditGrant g : grants) {
            if (g.getOwnerId() != null) {
                userIds.add(g.getOwnerId());
            }
            if (g.getGranteeUserId() != null) {
                userIds.add(g.getGranteeUserId());
            }
            if (g.getKbId() != null) {
                kbIds.add(g.getKbId());
            }
            if (g.getFileId() != null) {
                fileIds.add(g.getFileId());
            }
        }
        Map<Long, String> usernames = new HashMap<>();
        if (!userIds.isEmpty()) {
            for (UserAccount account : userMapper.selectBatchIds(userIds)) {
                usernames.put(account.getId(), account.getUsername());
            }
        }
        Map<String, KbSpace> spaces = spaceService.findSpacesByKbIds(kbIds);
        Map<String, KbFileBinding> bindings = bindingService.findActiveBindingsByFileIds(fileIds);

        List<KbEditGrantVO> result = new ArrayList<>(grants.size());
        for (KbEditGrant g : grants) {
            KbSpace space = spaces.get(g.getKbId());
            KbFileBinding binding = bindings.get(g.getKbId() + ":" + g.getFileId());
            result.add(new KbEditGrantVO(
                    g.getId(),
                    g.getKbId(),
                    space != null ? space.getName() : g.getKbId(),
                    g.getFileId(),
                    binding != null ? binding.getFileName() : g.getFileId(),
                    g.getOwnerId(),
                    usernames.getOrDefault(g.getOwnerId(), "user#" + g.getOwnerId()),
                    g.getGranteeUserId(),
                    usernames.getOrDefault(g.getGranteeUserId(), "user#" + g.getGranteeUserId()),
                    g.getInitiatedBy(),
                    g.getStatus(),
                    g.getReason(),
                    g.getExpiresAt(),
                    g.getDecidedAt(),
                    g.getCreateTime()));
        }
        return result;
    }

    private KbEditGrantVO toVO(KbEditGrant g) {
        return toVOs(List.of(g)).get(0);
    }
}
