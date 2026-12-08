package com.myzhgjb.idempotent.concurrency;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 同 key 并发只放行一个。
 *
 * <p>账本检查是"读-判断-写"，两个请求同时进来时会都看到"没有历史"，
 * 然后各自执行一次外部动作。所以查账本之前先按 key 抢锁，
 * 抢到锁之后再查一次账本（双重检查）。</p>
 */
@Component
public class ConcurrentGuard {

    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final AtomicInteger blocked = new AtomicInteger();
    private final AtomicInteger passed = new AtomicInteger();

    public <T> T runExclusive(String key, Supplier<T> body) {
        ReentrantLock lock = locks.computeIfAbsent(key, k -> new ReentrantLock());
        if (lock.isLocked()) {
            // 有别的请求正在处理同一个 key：本次必须排队等，不能并行执行
            blocked.incrementAndGet();
        }
        lock.lock();
        try {
            passed.incrementAndGet();
            return body.get();
        } finally {
            lock.unlock();
        }
    }

    public int blockedCount() {
        return blocked.get();
    }

    public int passedCount() {
        return passed.get();
    }

    public void reset() {
        locks.clear();
        blocked.set(0);
        passed.set(0);
    }
}
