package com.yuzhuo.filehub.rag;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuo.filehub.auth.AuthException;
import com.yuzhuo.filehub.auth.DownloadTicketService;
import com.yuzhuo.filehub.auth.UserPrincipal;
import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.common.LockRegistry;
import com.yuzhuo.filehub.entity.UserAccount;
import com.yuzhuo.filehub.mapper.UserAccountMapper;
import com.yuzhuo.filehub.rag.dto.CreateKbRequest;
import com.yuzhuo.filehub.rag.dto.KbMemberVO;
import com.yuzhuo.filehub.rag.dto.KbSpaceVO;
import com.yuzhuo.filehub.rag.dto.UpdateKbRequest;
import com.yuzhuo.filehub.rag.dto.UpsertMemberRequest;
import com.yuzhuo.filehub.rag.entity.KbFileBinding;
import com.yuzhuo.filehub.rag.entity.KbMember;
import com.yuzhuo.filehub.rag.entity.KbSpace;
import com.yuzhuo.filehub.rag.entity.RagOutboxEvent;
import com.yuzhuo.filehub.rag.mapper.KbEditGrantMapper;
import com.yuzhuo.filehub.rag.mapper.KbFileBindingMapper;
import com.yuzhuo.filehub.rag.mapper.KbMemberMapper;
import com.yuzhuo.filehub.rag.mapper.KbSpaceMapper;
import com.yuzhuo.filehub.rag.mapper.RagOutboxEventMapper;
import com.yuzhuo.filehub.util.PathUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 知识库空间与团队成员权限管理。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbSpaceService {

    private final KbSpaceMapper spaceMapper;
    private final KbMemberMapper memberMapper;
    private final KbFileBindingMapper bindingMapper;
    private final KbEditGrantMapper editGrantMapper;
    private final RagOutboxEventMapper outboxMapper;
    private final UserAccountMapper userMapper;
    private final DownloadTicketService ticketService;
    private final LockRegistry locks;
    private final RagProperties properties;
    private final ObjectMapper objectMapper;

    @Transactional(rollbackFor = Exception.class)
    public KbSpace ensurePersonalSpace(UserPrincipal user) {
        KbSpace existing = spaceMapper.findPersonalByOwner(user.id());
        if (existing != null) {
            return existing;
        }
        return locks.write("kb:personal:" + user.id(), () -> {
            KbSpace again = spaceMapper.findPersonalByOwner(user.id());
            if (again != null) {
                return again;
            }
            LocalDateTime now = LocalDateTime.now();
            KbSpace space = new KbSpace();
            space.setKbId(UUID.randomUUID().toString());
            space.setName(properties.getDefaultPersonalKbName());
            space.setDescription("默认个人知识库空间");
            space.setSpaceType(KbSpace.TYPE_PERSONAL);
            space.setOwnerId(user.id());
            space.setAutoFolders("[]");
            space.setCreateTime(now);
            space.setUpdateTime(now);
            spaceMapper.insert(space);

            KbMember member = new KbMember();
            member.setKbId(space.getKbId());
            member.setUserId(user.id());
            member.setRole(KbMember.ROLE_ADMIN);
            member.setCreateTime(now);
            memberMapper.insert(member);
            return space;
        });
    }

    public List<KbSpaceVO> listSpaces(UserPrincipal user) {
        ensurePersonalSpace(user);
        List<KbSpace> spaces = spaceMapper.listByMemberUserId(user.id());
        List<KbSpaceVO> result = new ArrayList<>(spaces.size());
        for (KbSpace space : spaces) {
            KbMember member = memberMapper.findByKbAndUser(space.getKbId(), user.id());
            result.add(toVO(space, member != null ? member.getRole() : KbMember.ROLE_VIEWER));
        }
        return result;
    }

    @Transactional(rollbackFor = Exception.class)
    public KbSpaceVO createSpace(CreateKbRequest req, UserPrincipal user) {
        String spaceType = normalizeSpaceType(req.spaceType());
        List<String> autoFolders = normalizeAutoFolders(req.autoFolders());
        LocalDateTime now = LocalDateTime.now();
        KbSpace space = new KbSpace();
        space.setKbId(UUID.randomUUID().toString());
        space.setName(req.name().trim());
        space.setDescription(req.description() == null ? "" : req.description().trim());
        space.setSpaceType(spaceType);
        space.setOwnerId(user.id());
        space.setAutoFolders(toJson(autoFolders));
        space.setCreateTime(now);
        space.setUpdateTime(now);
        spaceMapper.insert(space);

        KbMember member = new KbMember();
        member.setKbId(space.getKbId());
        member.setUserId(user.id());
        member.setRole(KbMember.ROLE_ADMIN);
        member.setCreateTime(now);
        memberMapper.insert(member);
        return toVO(space, KbMember.ROLE_ADMIN);
    }

    @Transactional(rollbackFor = Exception.class)
    public KbSpaceVO updateSpace(String kbId, UpdateKbRequest req, UserPrincipal user) {
        KbSpace space = requireSpaceForUpdate(kbId);
        KbMember actor = requireMember(kbId, user, KbMember.ROLE_ADMIN);
        if (req.name() != null && !req.name().isBlank()) {
            space.setName(req.name().trim());
        }
        if (req.description() != null) {
            space.setDescription(req.description().trim());
        }
        if (req.autoFolders() != null) {
            List<String> normalized = normalizeAutoFolders(req.autoFolders());
            boolean isCreator = space.getOwnerId().equals(user.id());
            // 仅创建者可配置自动同步目录；系统管理员仅允许清空止损，防止向其他用户目录强行配置自动纳管
            if (!isCreator && !(user.isAdmin() && normalized.isEmpty())) {
                throw AuthException.forbidden("只有知识库创建者可以修改自动同步目录");
            }
            if (!normalized.isEmpty()) {
                KbMember ownerMember = memberMapper.findByKbAndUser(kbId, space.getOwnerId());
                if (ownerMember == null || !KbMember.ROLE_ADMIN.equals(ownerMember.getRole())) {
                    throw AuthException.forbidden("知识库创建者已不再具有管理员权限，无法启用自动同步目录");
                }
            }
            space.setAutoFolders(toJson(normalized));
        }
        space.setUpdateTime(LocalDateTime.now());
        spaceMapper.updateById(space);
        return toVO(space, actor.getRole());
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteSpace(String kbId, UserPrincipal user) {
        KbSpace space = requireSpaceForUpdate(kbId);
        requireMember(kbId, user, KbMember.ROLE_ADMIN);
        if (KbSpace.TYPE_PERSONAL.equals(space.getSpaceType())
                && space.getOwnerId().equals(user.id())
                && spaceMapper.listByMemberUserId(user.id()).stream()
                .filter(s -> KbSpace.TYPE_PERSONAL.equals(s.getSpaceType()) && s.getOwnerId().equals(user.id()))
                .count() <= 1) {
            throw new BizException(43002, "默认个人知识库不能删除");
        }
        bindingMapper.deleteByKbId(kbId);
        editGrantMapper.deleteByKbId(kbId);
        memberMapper.deleteByKbId(kbId);
        spaceMapper.deleteById(space.getId());
        ticketService.revokeByKbId(kbId);

        LocalDateTime now = LocalDateTime.now();
        RagOutboxEvent event = new RagOutboxEvent();
        event.setEventType(RagOutboxEvent.TYPE_KB_DELETED);
        event.setKbId(kbId);
        event.setPayload(toJson(Map.of("eventType", RagOutboxEvent.TYPE_KB_DELETED, "kbId", kbId)));
        event.setDeliveryStatus(RagOutboxEvent.DELIVERY_PENDING);
        event.setRetryCount(0);
        event.setNextRetryAt(now);
        event.setCreatedAt(now);
        outboxMapper.insert(event);
    }

    public List<KbMemberVO> listMembers(String kbId, UserPrincipal user) {
        requireMember(kbId, user, KbMember.ROLE_VIEWER);
        List<KbMember> members = memberMapper.listByKbId(kbId);
        List<KbMemberVO> result = new ArrayList<>(members.size());
        for (KbMember m : members) {
            UserAccount account = userMapper.selectById(m.getUserId());
            String username = account != null ? account.getUsername() : "user#" + m.getUserId();
            result.add(new KbMemberVO(m.getUserId(), username, m.getRole(), m.getCreateTime()));
        }
        return result;
    }

    @Transactional(rollbackFor = Exception.class)
    public KbMemberVO upsertMember(String kbId, UpsertMemberRequest req, UserPrincipal user) {
        // 先锁定同一知识库行（事务结束才释放），序列化管理员人数校验与成员角色变更
        KbSpace space = requireSpaceForUpdate(kbId);
        requireMember(kbId, user, KbMember.ROLE_ADMIN);
        if (KbSpace.TYPE_PERSONAL.equals(space.getSpaceType())) {
            throw new BizException(43003, "个人知识库不支持添加其他成员，请创建团队知识库");
        }
        String role = normalizeRole(req.role());
        UserAccount target = userMapper.findByUsername(req.username().trim());
        if (target == null || !target.isActive()) {
            throw new BizException(10005, "用户不存在或已禁用：" + req.username());
        }
        KbMember existing = memberMapper.findByKbAndUser(kbId, target.getId());
        if (existing != null) {
            if (KbMember.ROLE_ADMIN.equals(existing.getRole())
                    && !KbMember.ROLE_ADMIN.equals(role)
                    && memberMapper.countAdmins(kbId) <= 1) {
                throw new BizException(43004, "知识库至少需要保留一名管理员");
            }
            existing.setRole(role);
            memberMapper.updateById(existing);
            if (space.getOwnerId().equals(target.getId()) && !KbMember.ROLE_ADMIN.equals(role)) {
                space.setAutoFolders("[]");
                space.setUpdateTime(LocalDateTime.now());
                spaceMapper.updateById(space);
            }
            return new KbMemberVO(target.getId(), target.getUsername(), role, existing.getCreateTime());
        }
        LocalDateTime now = LocalDateTime.now();
        KbMember created = new KbMember();
        created.setKbId(kbId);
        created.setUserId(target.getId());
        created.setRole(role);
        created.setCreateTime(now);
        memberMapper.insert(created);
        return new KbMemberVO(target.getId(), target.getUsername(), role, now);
    }

    @Transactional(rollbackFor = Exception.class)
    public void removeMember(String kbId, Long targetUserId, UserPrincipal user) {
        // 先锁定同一知识库行（事务结束才释放），序列化管理员人数校验与成员移除
        KbSpace space = requireSpaceForUpdate(kbId);
        requireMember(kbId, user, KbMember.ROLE_ADMIN);
        KbMember target = memberMapper.findByKbAndUser(kbId, targetUserId);
        if (target == null) {
            return;
        }
        if (KbMember.ROLE_ADMIN.equals(target.getRole()) && memberMapper.countAdmins(kbId) <= 1) {
            throw new BizException(43004, "不能移除最后一名管理员");
        }
        memberMapper.deleteByKbAndUser(kbId, targetUserId);
        editGrantMapper.deleteByKbAndGrantee(kbId, targetUserId);
        ticketService.revokeByKbAndUser(kbId, targetUserId);

        // 自动解绑被移出成员名下绑定在该知识库中的文件并通知 rag-service 清理索引
        LocalDateTime now = LocalDateTime.now();
        List<KbFileBinding> ownedBindings = bindingMapper.listByKbAndOwner(kbId, targetUserId);
        for (KbFileBinding b : ownedBindings) {
            bindingMapper.deleteById(b.getId());
            editGrantMapper.deleteByKbAndFile(kbId, b.getFileId());
            RagOutboxEvent event = new RagOutboxEvent();
            event.setEventType(RagOutboxEvent.TYPE_BINDING_REMOVE);
            event.setKbId(kbId);
            event.setFileId(b.getFileId());
            event.setFileHash(b.getFileHash());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("eventType", RagOutboxEvent.TYPE_BINDING_REMOVE);
            payload.put("kbId", kbId);
            payload.put("fileId", b.getFileId());
            event.setPayload(toJson(payload));
            event.setDeliveryStatus(RagOutboxEvent.DELIVERY_PENDING);
            event.setRetryCount(0);
            event.setNextRetryAt(now);
            event.setCreatedAt(now);
            outboxMapper.insert(event);
        }

        if (space.getOwnerId().equals(targetUserId)) {
            space.setAutoFolders("[]");
            space.setUpdateTime(now);
            spaceMapper.updateById(space);
        }
    }

    public KbSpace requireSpace(String kbId) {
        KbSpace space = spaceMapper.findByKbId(kbId);
        if (space == null) {
            throw new BizException(43000, "知识库不存在：" + kbId);
        }
        return space;
    }

    private KbSpace requireSpaceForUpdate(String kbId) {
        KbSpace space = spaceMapper.lockByKbId(kbId);
        if (space == null) {
            throw new BizException(43000, "知识库不存在：" + kbId);
        }
        return space;
    }

    public Map<String, KbSpace> findSpacesByKbIds(Collection<String> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, KbSpace> map = new LinkedHashMap<>();
        for (KbSpace space : spaceMapper.listByKbIds(kbIds)) {
            map.put(space.getKbId(), space);
        }
        return map;
    }

    public KbMember requireMember(String kbId, UserPrincipal user, String minRole) {
        if (user == null) {
            throw AuthException.unauthorized("请先登录");
        }
        requireSpace(kbId);
        KbMember member = memberMapper.findByKbAndUser(kbId, user.id());
        if (member == null) {
            throw AuthException.forbidden("你不是该知识库的成员");
        }
        if (KbMember.rankOf(member.getRole()) < KbMember.rankOf(minRole)) {
            throw AuthException.forbidden("当前知识库角色权限不足，需要 " + minRole);
        }
        return member;
    }

    public List<String> listAccessibleKbIds(UserPrincipal user) {
        if (user == null) {
            return List.of();
        }
        ensurePersonalSpace(user);
        return memberMapper.listKbIdsByUserId(user.id());
    }

    public List<String> resolveAuthorizedKbIds(List<String> requestedKbIds, UserPrincipal user) {
        List<String> accessible = listAccessibleKbIds(user);
        List<String> nonBlank = requestedKbIds == null ? List.of()
                : requestedKbIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .map(String::trim)
                .toList();
        if (nonBlank.isEmpty()) {
            return accessible;
        }
        LinkedHashSet<String> allowedSet = new LinkedHashSet<>(accessible);
        List<String> filtered = new ArrayList<>();
        for (String id : nonBlank) {
            if (!allowedSet.contains(id)) {
                throw AuthException.forbidden("无权访问指定知识库：" + id);
            }
            if (!filtered.contains(id)) {
                filtered.add(id);
            }
        }
        return filtered;
    }

    public List<String> parseAutoFolders(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private KbSpaceVO toVO(KbSpace space, String myRole) {
        UserAccount owner = userMapper.selectById(space.getOwnerId());
        String ownerName = owner != null ? owner.getUsername() : "user#" + space.getOwnerId();
        long fileCount = bindingMapper.countActiveByKbId(space.getKbId());
        long searchableCount = bindingMapper.countSearchableByKbId(space.getKbId());
        return new KbSpaceVO(
                space.getKbId(),
                space.getName(),
                space.getDescription(),
                space.getSpaceType(),
                space.getOwnerId(),
                ownerName,
                myRole,
                parseAutoFolders(space.getAutoFolders()),
                fileCount,
                searchableCount,
                space.getCreateTime(),
                space.getUpdateTime());
    }

    private List<String> normalizeAutoFolders(List<String> rawFolders) {
        if (rawFolders == null || rawFolders.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> clean = new LinkedHashSet<>();
        for (String folder : rawFolders) {
            if (folder != null && !folder.isBlank()) {
                clean.add(PathUtil.requireNonEmptyDir(folder));
            }
        }
        return new ArrayList<>(clean);
    }

    private static String normalizeSpaceType(String raw) {
        if (raw == null || raw.isBlank()) {
            return KbSpace.TYPE_TEAM;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (!KbSpace.TYPE_PERSONAL.equals(upper) && !KbSpace.TYPE_TEAM.equals(upper)) {
            throw new BizException(10001, "不支持的知识库类型：" + raw);
        }
        return upper;
    }

    private static String normalizeRole(String raw) {
        String upper = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!KbMember.ROLE_ADMIN.equals(upper)
                && !KbMember.ROLE_EDITOR.equals(upper)
                && !KbMember.ROLE_VIEWER.equals(upper)) {
            throw new BizException(10001, "不支持的知识库成员角色：" + raw);
        }
        return upper;
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("序列化 JSON 失败", e);
        }
    }
}
