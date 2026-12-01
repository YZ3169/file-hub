package com.yuzhuo.filehub.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuo.filehub.auth.AuthException;
import com.yuzhuo.filehub.auth.UserPrincipal;
import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.common.LockRegistry;
import com.yuzhuo.filehub.entity.FileInfo;
import com.yuzhuo.filehub.entity.UserAccount;
import com.yuzhuo.filehub.mapper.FileInfoMapper;
import com.yuzhuo.filehub.mapper.UserAccountMapper;
import com.yuzhuo.filehub.rag.dto.BindFilesRequest;
import com.yuzhuo.filehub.rag.dto.KbFileVO;
import com.yuzhuo.filehub.rag.dto.RagIndexStatusCallback;
import com.yuzhuo.filehub.rag.entity.KbEditGrant;
import com.yuzhuo.filehub.rag.entity.KbFileBinding;
import com.yuzhuo.filehub.rag.entity.KbMember;
import com.yuzhuo.filehub.rag.entity.KbSpace;
import com.yuzhuo.filehub.rag.entity.RagOutboxEvent;
import com.yuzhuo.filehub.rag.mapper.KbEditGrantMapper;
import com.yuzhuo.filehub.rag.mapper.KbFileBindingMapper;
import com.yuzhuo.filehub.rag.mapper.RagOutboxEventMapper;
import com.yuzhuo.filehub.service.FileStorageService;
import com.yuzhuo.filehub.util.PathUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 知识库与文件绑定管理、文件生命周期事件消费及索引状态同步。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbBindingService {

    private final KbSpaceService spaceService;
    private final KbFileBindingMapper bindingMapper;
    private final KbEditGrantMapper editGrantMapper;
    private final RagOutboxEventMapper outboxMapper;
    private final FileInfoMapper fileInfoMapper;
    private final UserAccountMapper userMapper;
    private final FileStorageService fileStorageService;
    private final LockRegistry locks;
    private final RagProperties properties;
    private final ObjectMapper objectMapper;

    public List<KbFileVO> listFiles(String kbId, UserPrincipal user) {
        spaceService.requireMember(kbId, user, KbMember.ROLE_VIEWER);
        List<KbFileBinding> bindings = bindingMapper.listActiveByKbId(kbId);
        if (bindings.isEmpty()) {
            return List.of();
        }
        Set<Long> ownerIds = new LinkedHashSet<>();
        for (KbFileBinding b : bindings) {
            if (b.getOwnerId() != null) {
                ownerIds.add(b.getOwnerId());
            }
        }
        Map<Long, String> usernames = new HashMap<>();
        if (!ownerIds.isEmpty()) {
            for (UserAccount account : userMapper.selectBatchIds(ownerIds)) {
                usernames.put(account.getId(), account.getUsername());
            }
        }

        LocalDateTime now = LocalDateTime.now();
        Set<String> approvedFileIds = new HashSet<>();
        Set<String> pendingFileIds = new HashSet<>();
        for (KbEditGrant g : editGrantMapper.listActiveOrPendingByKbAndGrantee(kbId, user.id())) {
            if (KbEditGrant.STATUS_APPROVED.equals(g.getStatus())) {
                if (g.getExpiresAt() == null || g.getExpiresAt().isAfter(now)) {
                    approvedFileIds.add(g.getFileId());
                }
            } else if (KbEditGrant.STATUS_PENDING.equals(g.getStatus())) {
                pendingFileIds.add(g.getFileId());
            }
        }

        List<KbFileVO> result = new ArrayList<>(bindings.size());
        for (KbFileBinding b : bindings) {
            String ownerName = usernames.getOrDefault(b.getOwnerId(), "user#" + b.getOwnerId());
            boolean isOwner = b.getOwnerId().equals(user.id());
            boolean hasGrant = !isOwner && approvedFileIds.contains(b.getFileId());
            boolean canEdit = isOwner || hasGrant;
            boolean pendingReq = !canEdit && pendingFileIds.contains(b.getFileId());
            result.add(new KbFileVO(
                    b.getKbId(),
                    b.getFileId(),
                    b.getFileHash(),
                    b.getFileName(),
                    b.getRelativePath(),
                    b.getOwnerId(),
                    ownerName,
                    b.getBindSource(),
                    b.getIndexStatus(),
                    b.getChunkCount() == null ? 0 : b.getChunkCount(),
                    b.getErrorMessage(),
                    canEdit,
                    properties.isTextEditable(b.getFileName()),
                    pendingReq,
                    b.getIndexedAt(),
                    b.getUpdateTime()));
        }
        return result;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Integer> bindFiles(String kbId, BindFilesRequest req, UserPrincipal user) {
        spaceService.requireMember(kbId, user, KbMember.ROLE_EDITOR);
        Set<FileInfo> targets = new LinkedHashSet<>();
        if (req.fileIds() != null) {
            for (String fid : req.fileIds()) {
                if (fid == null || fid.isBlank()) {
                    continue;
                }
                FileInfo info = fileStorageService.requireInfo(fid, user);
                if (info.getStatus() == FileInfo.STATUS_DONE) {
                    targets.add(info);
                }
            }
        }
        if (req.folderPath() != null && !req.folderPath().isBlank()) {
            String dir = PathUtil.requireNonEmptyDir(req.folderPath());
            String prefix = dir + "/";
            for (FileInfo info : fileInfoMapper.listDoneByOwner(user.id(), user.isAdmin())) {
                String rel = info.getRelativePath() == null ? "" : info.getRelativePath();
                if (rel.startsWith(prefix)) {
                    targets.add(info);
                }
            }
        }
        int bound = 0;
        int skipped = 0;
        for (FileInfo info : targets) {
            if (!isIndexable(info)) {
                skipped++;
                continue;
            }
            upsertBinding(kbId, info, KbFileBinding.SOURCE_MANUAL);
            bound++;
        }
        return Map.of("bound", bound, "skipped", skipped);
    }

    @Transactional(rollbackFor = Exception.class)
    public void unbindFile(String kbId, String fileId, UserPrincipal user) {
        if (user == null) {
            throw AuthException.unauthorized("请先登录");
        }
        spaceService.requireSpace(kbId);
        KbFileBinding existing = bindingMapper.findByKbAndFile(kbId, fileId);
        if (existing == null) {
            spaceService.requireMember(kbId, user, KbMember.ROLE_EDITOR);
            return;
        }
        // 文件所有者即便已被降级或移出知识库，仍允许主动解绑自己的文件
        boolean isFileOwner = existing.getOwnerId() != null && existing.getOwnerId().equals(user.id());
        if (!isFileOwner) {
            spaceService.requireMember(kbId, user, KbMember.ROLE_EDITOR);
        }
        bindingMapper.deleteById(existing.getId());
        editGrantMapper.deleteByKbAndFile(kbId, fileId);
        enqueueEvent(RagOutboxEvent.TYPE_BINDING_REMOVE, kbId, fileId, existing.getFileHash(),
                Map.of("eventType", RagOutboxEvent.TYPE_BINDING_REMOVE,
                        "kbId", kbId,
                        "fileId", fileId));
    }

    @Transactional(rollbackFor = Exception.class)
    public int reindex(String kbId, String fileId, UserPrincipal user) {
        spaceService.requireMember(kbId, user, KbMember.ROLE_EDITOR);
        List<KbFileBinding> targets;
        if (fileId != null && !fileId.isBlank()) {
            KbFileBinding one = bindingMapper.findByKbAndFile(kbId, fileId);
            targets = one != null && one.getActive() == 1 ? List.of(one) : List.of();
        } else {
            targets = bindingMapper.listActiveByKbId(kbId);
        }
        LocalDateTime now = LocalDateTime.now();
        int queued = 0;
        for (KbFileBinding b : targets) {
            FileInfo info = fileStorageService.findDoneUnchecked(b.getFileId());
            if (info == null) {
                continue;
            }
            if (!isIndexable(info)) {
                b.setIndexStatus(KbFileBinding.STATUS_SKIPPED);
                b.setErrorMessage(skipReason(info));
                b.setUpdateTime(now);
                bindingMapper.updateById(b);
                continue;
            }
            b.setFileHash(info.getFileHash());
            b.setFileName(info.getFileName());
            b.setRelativePath(info.getRelativePath() == null ? "" : info.getRelativePath());
            b.setIndexStatus(KbFileBinding.STATUS_PENDING);
            b.setErrorMessage(null);
            b.setUpdateTime(now);
            bindingMapper.updateById(b);
            enqueueUpsert(b);
            queued++;
        }
        return queued;
    }

    public KbFileBinding requireActiveBinding(String kbId, String fileId) {
        KbFileBinding binding = bindingMapper.findByKbAndFile(kbId, fileId);
        if (binding == null || binding.getActive() == null || binding.getActive() != 1) {
            throw new BizException(43005, "该文件未绑定到指定知识库或已移入回收站");
        }
        return binding;
    }

    public boolean isBindingActive(String kbId, String fileId) {
        return findActiveBinding(kbId, fileId) != null;
    }

    public boolean existsActiveBindingForFile(String fileId) {
        return fileId != null && !fileId.isBlank() && bindingMapper.existsActiveByFileId(fileId);
    }

    public boolean isSupportedForIndex(String fileName) {
        return properties.isSupportedForIndex(fileName);
    }

    public KbFileBinding findActiveBinding(String kbId, String fileId) {
        KbFileBinding binding = bindingMapper.findByKbAndFile(kbId, fileId);
        return binding != null && binding.getActive() != null && binding.getActive() == 1 ? binding : null;
    }

    public Map<String, KbFileBinding> findActiveBindingsByFileIds(Collection<String> fileIds) {
        if (fileIds == null || fileIds.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, KbFileBinding> map = new HashMap<>();
        for (KbFileBinding b : bindingMapper.listActiveByFileIds(fileIds)) {
            map.put(b.getKbId() + ":" + b.getFileId(), b);
        }
        return map;
    }

    public void applyIndexStatusCallback(RagIndexStatusCallback cb) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime indexedAt = (KbFileBinding.STATUS_READY.equals(cb.indexStatus())
                || KbFileBinding.STATUS_FTS_ONLY.equals(cb.indexStatus())) ? now : null;
        bindingMapper.updateIndexStatus(
                cb.kbId(),
                cb.fileId(),
                cb.fileHash(),
                cb.indexStatus(),
                Math.max(0, cb.chunkCount()),
                truncate(cb.errorMessage(), 500),
                indexedAt,
                now);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public void onFileLifecycle(FileLifecycleEvent event) {
        if (event == null || event.fileId() == null) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        switch (event.type()) {
            case READY, MOVED -> {
                List<KbFileBinding> existingList = bindingMapper.listByFileId(event.fileId());
                boolean indexable = isIndexable(event.fileName(), event.fileSize());
                String rel = event.relativePath() == null ? "" : event.relativePath();
                for (KbFileBinding b : existingList) {
                    boolean contentChanged = !Objects.equals(event.fileHash(), b.getFileHash());
                    String previousStatus = b.getIndexStatus();
                    b.setFileHash(event.fileHash());
                    b.setFileName(event.fileName());
                    b.setRelativePath(rel);
                    b.setUpdateTime(now);
                    if (b.getActive() != null && b.getActive() == 1) {
                        // 自动纳管目录的文件被移出同步目录时，自动解绑并移除索引
                        if (event.type() == FileLifecycleEvent.Type.MOVED
                                && KbFileBinding.SOURCE_AUTO_FOLDER.equals(b.getBindSource())
                                && !matchesSpaceAutoFolders(b.getKbId(), rel)) {
                            b.setActive(0);
                            bindingMapper.updateById(b);
                            enqueueRemove(b);
                            continue;
                        }
                        if (!indexable) {
                            b.setIndexStatus(KbFileBinding.STATUS_SKIPPED);
                            b.setErrorMessage(skipReason(event.fileName(), event.fileSize()));
                            bindingMapper.updateById(b);
                            enqueueRemove(b);
                        } else {
                            if (contentChanged || KbFileBinding.STATUS_SKIPPED.equals(previousStatus)) {
                                b.setIndexStatus(KbFileBinding.STATUS_PENDING);
                                b.setErrorMessage(null);
                            }
                            bindingMapper.updateById(b);
                            enqueueUpsert(b);
                        }
                    } else {
                        bindingMapper.updateById(b);
                    }
                }
                // RAG 未开启时仅维护已有绑定和 outbox，不自动新增绑定
                if (properties.isEnabled() && event.ownerId() != null) {
                    applyAutoFolders(event);
                }
            }
            case UPDATED -> {
                // 覆盖提交后才收到通知。锁住当前行直到绑定和 outbox 提交，忽略延迟的旧版本。
                FileInfo current = fileInfoMapper.lockDoneByFileId(event.fileId());
                if (current == null || !Objects.equals(current.getFileHash(), event.fileHash())) {
                    return;
                }
                for (KbFileBinding b : bindingMapper.listByFileId(event.fileId())) {
                    b.setFileHash(current.getFileHash());
                    b.setFileName(current.getFileName());
                    b.setRelativePath(current.getRelativePath() == null ? "" : current.getRelativePath());
                    b.setUpdateTime(now);
                    if (b.getActive() != null && b.getActive() == 1) {
                        if (isIndexable(current)) {
                            b.setIndexStatus(KbFileBinding.STATUS_PENDING);
                            b.setErrorMessage(null);
                            bindingMapper.updateById(b);
                            enqueueUpsert(b);
                        } else {
                            b.setIndexStatus(KbFileBinding.STATUS_SKIPPED);
                            b.setErrorMessage(skipReason(current));
                            bindingMapper.updateById(b);
                            enqueueRemove(b);
                        }
                    } else {
                        bindingMapper.updateById(b);
                    }
                }
            }
            case TRASHED -> {
                for (KbFileBinding b : bindingMapper.listByFileId(event.fileId())) {
                    if (b.getActive() != null && b.getActive() == 1) {
                        b.setActive(0);
                        b.setUpdateTime(now);
                        bindingMapper.updateById(b);
                        enqueueRemove(b);
                    }
                }
            }
            case RESTORED -> {
                FileInfo current = fileInfoMapper.lockDoneByFileId(event.fileId());
                if (current == null) {
                    return;
                }
                for (KbFileBinding b : bindingMapper.listByFileId(event.fileId())) {
                    if (KbFileBinding.SOURCE_AUTO_FOLDER.equals(b.getBindSource())
                            && !matchesSpaceAutoFolders(b.getKbId(), current.getRelativePath())) {
                        continue;
                    }
                    b.setActive(1);
                    b.setFileHash(current.getFileHash());
                    b.setFileName(current.getFileName());
                    b.setRelativePath(current.getRelativePath() == null ? "" : current.getRelativePath());
                    b.setUpdateTime(now);
                    if (isIndexable(current)) {
                        b.setIndexStatus(KbFileBinding.STATUS_PENDING);
                        b.setErrorMessage(null);
                        bindingMapper.updateById(b);
                        enqueueUpsert(b);
                    } else {
                        b.setIndexStatus(KbFileBinding.STATUS_SKIPPED);
                        b.setErrorMessage(skipReason(current));
                        bindingMapper.updateById(b);
                    }
                }
            }
            case DELETED -> {
                List<KbFileBinding> existingList = bindingMapper.listByFileId(event.fileId());
                if (!existingList.isEmpty()) {
                    for (KbFileBinding b : existingList) {
                        enqueueRemove(b);
                    }
                    bindingMapper.deleteByFileId(event.fileId());
                }
                editGrantMapper.deleteByFileId(event.fileId());
            }
        }
    }

    private boolean matchesSpaceAutoFolders(String kbId, String relativePath) {
        if (relativePath == null || relativePath.isEmpty()) {
            return false;
        }
        KbSpace space = kbSpaceMapperRef().findByKbId(kbId);
        if (space == null) {
            return false;
        }
        List<String> prefixes = spaceService.parseAutoFolders(space.getAutoFolders());
        return prefixes.stream().anyMatch(dir -> relativePath.startsWith(dir + "/"));
    }

    private void applyAutoFolders(FileLifecycleEvent event) {
        String rel = event.relativePath() == null ? "" : event.relativePath();
        if (rel.isEmpty()) {
            return;
        }
        for (KbSpace space : spaceInfoWithAutoFolders(event.ownerId())) {
            List<String> prefixes = spaceService.parseAutoFolders(space.getAutoFolders());
            boolean matched = prefixes.stream().anyMatch(dir -> rel.startsWith(dir + "/"));
            if (!matched) {
                continue;
            }
            KbFileBinding existing = bindingMapper.findByKbAndFile(space.getKbId(), event.fileId());
            if (existing == null || existing.getActive() == null || existing.getActive() != 1) {
                FileInfo synthetic = new FileInfo();
                synthetic.setFileId(event.fileId());
                synthetic.setOwnerId(event.ownerId());
                synthetic.setFileName(event.fileName());
                synthetic.setRelativePath(rel);
                synthetic.setFileHash(event.fileHash());
                synthetic.setFileSize(event.fileSize());
                upsertBinding(space.getKbId(), synthetic, KbFileBinding.SOURCE_AUTO_FOLDER);
            }
        }
    }

    private List<KbSpace> spaceInfoWithAutoFolders(Long ownerId) {
        return spaceServiceAutoFoldersLookup(ownerId);
    }

    private List<KbSpace> spaceServiceAutoFoldersLookup(Long ownerId) {
        // 仅检查文件所有者自己名下配置的自动同步目录，防止跨账号自动拉取
        return kbSpaceMapperRef().listWithAutoFoldersByOwner(ownerId);
    }

    private com.yuzhuo.filehub.rag.mapper.KbSpaceMapper kbSpaceMapper;

    @org.springframework.beans.factory.annotation.Autowired
    public void setKbSpaceMapper(com.yuzhuo.filehub.rag.mapper.KbSpaceMapper kbSpaceMapper) {
        this.kbSpaceMapper = kbSpaceMapper;
    }

    private com.yuzhuo.filehub.rag.mapper.KbSpaceMapper kbSpaceMapperRef() {
        return kbSpaceMapper;
    }

    private KbFileBinding upsertBinding(String kbId, FileInfo info, String source) {
        return locks.write("kb:bind:" + kbId + ":" + info.getFileId(), () -> {
            LocalDateTime now = LocalDateTime.now();
            boolean indexable = isIndexable(info);
            KbFileBinding existing = bindingMapper.findByKbAndFile(kbId, info.getFileId());
            if (existing != null) {
                return updateExistingBinding(existing, info, indexable, now);
            }
            KbFileBinding row = new KbFileBinding();
            row.setKbId(kbId);
            row.setFileId(info.getFileId());
            row.setFileHash(info.getFileHash());
            row.setFileName(info.getFileName());
            row.setRelativePath(info.getRelativePath() == null ? "" : info.getRelativePath());
            row.setOwnerId(info.getOwnerId() == null ? 0L : info.getOwnerId());
            row.setBindSource(source);
            row.setIndexStatus(indexable ? KbFileBinding.STATUS_PENDING : KbFileBinding.STATUS_SKIPPED);
            row.setChunkCount(0);
            row.setErrorMessage(indexable ? null : skipReason(info));
            row.setActive(1);
            row.setCreateTime(now);
            row.setUpdateTime(now);
            try {
                bindingMapper.insert(row);
            } catch (DuplicateKeyException e) {
                KbFileBinding concurrent = bindingMapper.findByKbAndFile(kbId, info.getFileId());
                if (concurrent != null) {
                    return updateExistingBinding(concurrent, info, indexable, now);
                }
                throw e;
            }
            if (indexable) {
                enqueueUpsert(row);
            }
            return row;
        });
    }

    private KbFileBinding updateExistingBinding(KbFileBinding existing, FileInfo info,
                                                boolean indexable, LocalDateTime now) {
        existing.setFileHash(info.getFileHash());
        existing.setFileName(info.getFileName());
        existing.setRelativePath(info.getRelativePath() == null ? "" : info.getRelativePath());
        existing.setActive(1);
        existing.setIndexStatus(indexable ? KbFileBinding.STATUS_PENDING : KbFileBinding.STATUS_SKIPPED);
        existing.setErrorMessage(indexable ? null : skipReason(info));
        existing.setUpdateTime(now);
        bindingMapper.updateById(existing);
        if (indexable) {
            enqueueUpsert(existing);
        }
        return existing;
    }

    private void enqueueUpsert(KbFileBinding b) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventType", RagOutboxEvent.TYPE_BINDING_UPSERT);
        payload.put("kbId", b.getKbId());
        payload.put("fileId", b.getFileId());
        payload.put("fileHash", b.getFileHash());
        payload.put("fileName", b.getFileName());
        payload.put("relativePath", b.getRelativePath() == null ? "" : b.getRelativePath());
        enqueueEvent(RagOutboxEvent.TYPE_BINDING_UPSERT, b.getKbId(), b.getFileId(), b.getFileHash(), payload);
    }

    private void enqueueRemove(KbFileBinding b) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventType", RagOutboxEvent.TYPE_BINDING_REMOVE);
        payload.put("kbId", b.getKbId());
        payload.put("fileId", b.getFileId());
        enqueueEvent(RagOutboxEvent.TYPE_BINDING_REMOVE, b.getKbId(), b.getFileId(), b.getFileHash(), payload);
    }

    private void enqueueEvent(String type, String kbId, String fileId, String fileHash, Map<String, Object> payload) {
        LocalDateTime now = LocalDateTime.now();
        RagOutboxEvent event = new RagOutboxEvent();
        event.setEventType(type);
        event.setKbId(kbId);
        event.setFileId(fileId);
        event.setFileHash(fileHash);
        try {
            event.setPayload(objectMapper.writeValueAsString(payload));
        } catch (Exception e) {
            throw new IllegalStateException("序列化事件失败", e);
        }
        event.setDeliveryStatus(RagOutboxEvent.DELIVERY_PENDING);
        event.setRetryCount(0);
        event.setNextRetryAt(now);
        event.setCreatedAt(now);
        outboxMapper.insert(event);
    }

    private boolean hasValidApprovedGrant(String kbId, String fileId, Long userId, LocalDateTime now) {
        List<KbEditGrant> grants = editGrantMapper.findApprovedForUser(kbId, fileId, userId);
        for (KbEditGrant g : grants) {
            if (g.getExpiresAt() == null || g.getExpiresAt().isAfter(now)) {
                return true;
            }
        }
        return false;
    }

    private boolean isIndexable(FileInfo info) {
        return isIndexable(info.getFileName(), info.getFileSize() == null ? 0L : info.getFileSize());
    }

    private boolean isIndexable(String fileName, long fileSize) {
        return fileSize > 0
                && fileSize <= properties.getMaxIndexFileBytes()
                && properties.isSupportedForIndex(fileName);
    }

    private String skipReason(FileInfo info) {
        return skipReason(info.getFileName(), info.getFileSize() == null ? 0L : info.getFileSize());
    }

    private String skipReason(String fileName, long fileSize) {
        if (fileSize <= 0) {
            return "空文件不参与索引";
        }
        if (fileSize > properties.getMaxIndexFileBytes()) {
            return "文件大小超过索引上限";
        }
        return "暂不支持解析该文件格式";
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max);
    }
}
