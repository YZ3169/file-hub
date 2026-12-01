package com.yuzhuo.filehub.service;

import com.yuzhuo.filehub.auth.UserPrincipal;
import com.yuzhuo.filehub.common.BizException;
import com.yuzhuo.filehub.config.StorageProperties;
import com.yuzhuo.filehub.entity.FileInfo;
import com.yuzhuo.filehub.entity.UserAccount;
import com.yuzhuo.filehub.mapper.FileInfoMapper;
import com.yuzhuo.filehub.mapper.UserAccountMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.function.Supplier;

/**
 * 用户存储配额服务。
 *
 * <p>{@code storage_quota_bytes = -1} 表示不限制；{@code >= 0} 表示逻辑空间上限（含上传中、已完成与回收站）。</p>
 */
@Service
@RequiredArgsConstructor
public class QuotaService {

    private final UserAccountMapper userMapper;
    private final FileInfoMapper fileInfoMapper;
    private final StorageProperties props;

    private TransactionTemplate transactionTemplate;

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public long quotaBytesFor(Long userId) {
        if (userId == null) {
            return -1L;
        }
        UserAccount account = userMapper.selectById(userId);
        if (account != null && account.getStorageQuotaBytes() != null && account.getStorageQuotaBytes() >= 0) {
            return account.getStorageQuotaBytes();
        }
        return props.getQuota().getDefaultBytes();
    }

    public long usedBytesFor(Long userId) {
        if (userId == null) {
            return 0L;
        }
        return fileInfoMapper.sumQuotaUsedByOwner(userId);
    }

    /** 返回剩余可用字节数，-1 表示不限制 */
    public long remainingBytesFor(UserPrincipal user) {
        if (user == null) {
            return -1L;
        }
        return remainingBytesForOwnerId(user.id());
    }

    /** 按用户 ID 返回剩余可用字节数，-1 表示不限制 */
    public long remainingBytesForOwnerId(Long ownerId) {
        if (ownerId == null) {
            return -1L;
        }
        long quota = quotaBytesFor(ownerId);
        if (quota < 0) {
            return -1L;
        }
        long used = usedBytesFor(ownerId);
        return Math.max(0L, quota - used);
    }

    public void checkCanAllocate(UserPrincipal user, long additionalBytes) {
        if (user == null || additionalBytes <= 0) {
            return;
        }
        checkCanAllocateForOwnerId(user.id(), additionalBytes);
    }

    public void checkCanAllocateForOwnerId(Long ownerId, long additionalBytes) {
        if (ownerId == null || additionalBytes <= 0) {
            return;
        }
        long quota = quotaBytesFor(ownerId);
        if (quota < 0) {
            return;
        }
        long used = usedBytesFor(ownerId);
        if (additionalBytes > quota - used) {
            throw new BizException(41001,
                    "存储空间不足：已用 " + used + " 字节，新增 " + additionalBytes + " 字节将超过配额 " + quota + " 字节");
        }
    }

    /**
     * 原子预留空间：在一个数据库事务里先锁住用户行，再汇总用量、检查余额、执行写入。
     *
     * <p>单独调用 {@link #checkCanAllocate} 再插入是「先查后写」：同一账号的两个请求可以
     * 同时读到同一份余额并都通过。这里把写入动作（插入占用配额的 file_info 行）放进同一事务，
     * 行锁让同一用户的预留串行化，提交后下一个请求才能汇总到新行。
     * 跨实例同样有效，因为串行化点在数据库而不是 JVM。</p>
     *
     * @param additionalBytes 净增字节数；≤ 0 时不做检查，只执行写入
     * @param insert          写入动作，必须在本方法内完成（返回前即提交）
     */
    public <T> T allocate(UserPrincipal user, long additionalBytes, Supplier<T> insert) {
        return replaceAndAllocate(user, additionalBytes, null, insert);
    }

    /**
     * 原子替换并预留空间：在一个数据库事务里先锁住用户行，执行旧记录清理（若提供），
     * 再汇总当前真实用量、检查余额并写入新记录。
     *
     * <p>如果先在事务外估算待删除旧文件的大小，并发请求把旧文件删掉并占满配额后，
     * 过期抵扣值就会让总用量突破配额上限。把「删除旧行 + 汇总用量 + 校验 + 插入新行」
     * 放进同一事务，配额抵扣永远与实际释放的字节一致；校验不通过时整个事务回滚，
     * 旧记录也会原样保留。</p>
     *
     * @param newBytes    新文件字节数；≤ 0 时不做配额检查
     * @param beforeCheck 同事务内先于用量汇总执行的动作（如删除被覆盖的旧记录），可为 null
     * @param insert      写入动作，必须在本方法内完成（返回前即提交）
     */
    public <T> T replaceAndAllocate(UserPrincipal user, long newBytes,
                                    Runnable beforeCheck, Supplier<T> insert) {
        if (transactionTemplate == null) {
            if (beforeCheck != null) {
                beforeCheck.run();
            }
            if (user != null && newBytes > 0) {
                checkCanAllocate(user, newBytes);
            }
            return insert.get();
        }
        return transactionTemplate.execute(status -> {
            if (user != null && user.id() != null) {
                userMapper.lockForQuota(user.id());
            }
            if (beforeCheck != null) {
                beforeCheck.run();
            }
            if (user != null && newBytes > 0) {
                checkCanAllocate(user, newBytes);
            }
            return insert.get();
        });
    }

    /**
     * 原地内容覆盖配额校验与条件更新：在 {@code lockForQuota(ownerId)} 事务内重查文件状态、
     * 校验可选乐观锁哈希、执行 {@code status = 1} 条件更新，更新后再复核总配额；超限自动回滚。
     */
    public FileInfo updateInPlaceForOwner(Long ownerId,
                                          Long rowId,
                                          long newSize,
                                          String newHash,
                                          int chunkSize,
                                          int chunkTotal,
                                          String newStoragePath,
                                          String expectedFileHash) {
        if (transactionTemplate == null) {
            FileInfo current = fileInfoMapper.selectById(rowId);
            if (current == null || current.getStatus() != FileInfo.STATUS_DONE) {
                throw new BizException(10005, "目标文件已被替换或删除");
            }
            if (expectedFileHash != null && !expectedFileHash.isBlank()
                    && !expectedFileHash.equalsIgnoreCase(current.getFileHash())) {
                throw new BizException(43013, "文件已被他人修改，请刷新后重新编辑");
            }
            long oldSize = current.getFileSize() == null ? 0L : current.getFileSize();
            long delta = newSize - oldSize;
            if (ownerId != null && delta > 0) {
                checkCanAllocateForOwnerId(ownerId, delta);
            }
            LocalDateTime now = LocalDateTime.now();
            int updated = fileInfoMapper.updateInPlaceContent(
                    rowId, newSize, newHash, chunkSize, chunkTotal, newStoragePath, now, expectedFileHash);
            if (updated != 1) {
                if (expectedFileHash != null && !expectedFileHash.isBlank()) {
                    FileInfo latest = fileInfoMapper.selectById(rowId);
                    if (latest != null && latest.getStatus() == FileInfo.STATUS_DONE
                            && !expectedFileHash.equalsIgnoreCase(latest.getFileHash())) {
                        throw new BizException(43013, "文件已被他人修改，请刷新后重新编辑");
                    }
                }
                throw new BizException(10005, "目标文件已被替换或删除");
            }
            current.setFileSize(newSize);
            current.setFileHash(newHash);
            current.setChunkSize(chunkSize);
            current.setChunkTotal(chunkTotal);
            current.setStoragePath(newStoragePath);
            current.setUpdateTime(now);
            return current;
        }
        return transactionTemplate.execute(status -> {
            if (ownerId != null) {
                userMapper.lockForQuota(ownerId);
            }
            FileInfo current = fileInfoMapper.selectById(rowId);
            if (current == null || current.getStatus() != FileInfo.STATUS_DONE) {
                throw new BizException(10005, "目标文件已被替换或删除");
            }
            if (expectedFileHash != null && !expectedFileHash.isBlank()
                    && !expectedFileHash.equalsIgnoreCase(current.getFileHash())) {
                throw new BizException(43013, "文件已被他人修改，请刷新后重新编辑");
            }
            LocalDateTime now = LocalDateTime.now();
            int updated = fileInfoMapper.updateInPlaceContent(
                    rowId, newSize, newHash, chunkSize, chunkTotal, newStoragePath, now, expectedFileHash);
            if (updated != 1) {
                if (expectedFileHash != null && !expectedFileHash.isBlank()) {
                    FileInfo latest = fileInfoMapper.selectById(rowId);
                    if (latest != null && latest.getStatus() == FileInfo.STATUS_DONE
                            && !expectedFileHash.equalsIgnoreCase(latest.getFileHash())) {
                        throw new BizException(43013, "文件已被他人修改，请刷新后重新编辑");
                    }
                }
                throw new BizException(10005, "目标文件已被替换或删除");
            }
            if (ownerId != null) {
                long quota = quotaBytesFor(ownerId);
                if (quota >= 0) {
                    long used = usedBytesFor(ownerId);
                    if (used > quota) {
                        throw new BizException(41001,
                                "存储空间不足：更新后已用 " + used + " 字节，将超过配额 " + quota + " 字节");
                    }
                }
            }
            current.setFileSize(newSize);
            current.setFileHash(newHash);
            current.setChunkSize(chunkSize);
            current.setChunkTotal(chunkTotal);
            current.setStoragePath(newStoragePath);
            current.setUpdateTime(now);
            return current;
        });
    }
}
