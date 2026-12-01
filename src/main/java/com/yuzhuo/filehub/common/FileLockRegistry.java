package com.yuzhuo.filehub.common;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * 按 key 隔离的读写锁（单 JVM）。
 *
 * <p>单实例部署下，用它串行化同一个文件的落盘、合并、删除和清理：
 * 分片上传之间共享读锁（4 个并发分片互不阻塞），合并 / 删除 / 清理拿写锁。
 * 于是「合并时还有分片落盘」「清理刚好把正在提交分片的任务删掉」这类竞态，
 * 在进入磁盘操作之前就被挡住。</p>
 *
 * <p>为什么不直接用数据库行锁：合并是秒级的长操作，不能占着数据库连接和行锁；
 * 而且分片之间必须允许并发，行锁会把它们串成一条线。代价是它只在<b>单 JVM</b>内有效，
 * 多实例部署要换成 Redis 分布式锁（{@code RedisLockRegistry}）。</p>
 */
public class FileLockRegistry implements LockRegistry {

    private static final class Entry {
        final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
        int users;
    }

    private final Map<String, Entry> entries = new HashMap<>();

    @Override
    public <T> T read(String key, Supplier<T> action) {
        return withLock(key, false, action);
    }

    @Override
    public void readVoid(String key, Runnable action) {
        read(key, () -> {
            action.run();
            return null;
        });
    }

    @Override
    public <T> T write(String key, Supplier<T> action) {
        return withLock(key, true, action);
    }

    private <T> T withLock(String key, boolean write, Supplier<T> action) {
        Entry entry = retain(key);
        Lock lock = write ? entry.lock.writeLock() : entry.lock.readLock();
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
            release(key, entry);
        }
    }

    @Override
    public void writeVoid(String key, Runnable action) {
        write(key, () -> {
            action.run();
            return null;
        });
    }

    /**
     * 锁被其他线程占用时跳过本次清理。
     */
    @Override
    public boolean tryWrite(String key, Runnable action) {
        Entry entry = retain(key);
        Lock lock = entry.lock.writeLock();
        if (!lock.tryLock()) {
            release(key, entry);
            return false;
        }
        try {
            action.run();
            return true;
        } finally {
            lock.unlock();
            release(key, entry);
        }
    }

    // 等待者也持有引用，只有最后一个使用者离开后才能移除该 key 的锁。
    private synchronized Entry retain(String key) {
        Entry entry = entries.computeIfAbsent(key, ignored -> new Entry());
        entry.users++;
        return entry;
    }

    private synchronized void release(String key, Entry entry) {
        if (--entry.users == 0) {
            entries.remove(key);
        }
    }
}
