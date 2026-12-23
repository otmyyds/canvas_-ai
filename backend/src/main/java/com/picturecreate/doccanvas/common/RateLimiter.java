package com.picturecreate.doccanvas.common;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.springframework.scheduling.annotation.Scheduled;

/**
 * 单实例内存滑动窗口限流器：按 key 限制窗口内的请求次数。
 * 仅适用于 README 声明的单实例部署；多实例部署时每个实例各自计数，不共享配额。
 */
public class RateLimiter {

    private final LongSupplier clock;
    private final Map<String, ArrayDeque<Long>> windows = new ConcurrentHashMap<>();

    public RateLimiter() {
        this(System::currentTimeMillis);
    }

    /** 供单元测试注入可控时钟 */
    public RateLimiter(LongSupplier clock) {
        this.clock = clock;
    }

    public boolean tryAcquire(String key, int limit, long windowMs) {
        long now = clock.getAsLong();
        ArrayDeque<Long> timestamps = windows.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (timestamps) {
            prune(timestamps, now - windowMs);
            if (timestamps.size() >= limit) {
                return false;
            }
            timestamps.addLast(now);
            return true;
        }
    }

    /** 清理超过 1 小时没有请求的 key，防止内存随访问来源无限增长 */
    @Scheduled(fixedDelay = 600_000)
    public void cleanupExpired() {
        long cutoff = clock.getAsLong() - 3_600_000L;
        for (Map.Entry<String, ArrayDeque<Long>> entry : windows.entrySet()) {
            ArrayDeque<Long> timestamps = entry.getValue();
            synchronized (timestamps) {
                prune(timestamps, cutoff);
                if (timestamps.isEmpty()) {
                    windows.remove(entry.getKey(), timestamps);
                }
            }
        }
    }

    private void prune(ArrayDeque<Long> timestamps, long cutoff) {
        while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoff) {
            timestamps.pollFirst();
        }
    }
}
