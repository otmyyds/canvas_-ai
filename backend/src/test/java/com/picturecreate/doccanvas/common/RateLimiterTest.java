package com.picturecreate.doccanvas.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("内存滑动窗口限流器")
class RateLimiterTest {

    @Test
    @DisplayName("窗口内超过上限后拒绝，窗口滑过后恢复放行")
    void slidingWindow() {
        AtomicLong now = new AtomicLong(1_000L);
        RateLimiter limiter = new RateLimiter(now::get);

        assertThat(limiter.tryAcquire("login:1.1.1.1", 2, 1_000L)).isTrue();
        now.addAndGet(100);
        assertThat(limiter.tryAcquire("login:1.1.1.1", 2, 1_000L)).isTrue();
        assertThat(limiter.tryAcquire("login:1.1.1.1", 2, 1_000L)).isFalse();

        // 不同 key 互不影响
        assertThat(limiter.tryAcquire("login:2.2.2.2", 2, 1_000L)).isTrue();

        // 第一条记录滑出窗口（t=1000 <= 2000-1000），第二条仍在窗口内，因此只剩一个名额
        now.addAndGet(900);
        assertThat(limiter.tryAcquire("login:1.1.1.1", 2, 1_000L)).isTrue();
        assertThat(limiter.tryAcquire("login:1.1.1.1", 2, 1_000L)).isFalse();
    }

    @Test
    @DisplayName("cleanupExpired 清理长时间无请求的 key")
    void cleanupExpired() {
        AtomicLong now = new AtomicLong(1_000L);
        RateLimiter limiter = new RateLimiter(now::get);
        assertThat(limiter.tryAcquire("old:ip", 5, 10_000L)).isTrue();
        now.addAndGet(3_600_001L);
        limiter.cleanupExpired();
        // key 被清理后不会保留旧计数，可以重新放行
        for (int i = 0; i < 5; i++) {
            assertThat(limiter.tryAcquire("old:ip", 5, 10_000L)).isTrue();
        }
        assertThat(limiter.tryAcquire("old:ip", 5, 10_000L)).isFalse();
    }
}
