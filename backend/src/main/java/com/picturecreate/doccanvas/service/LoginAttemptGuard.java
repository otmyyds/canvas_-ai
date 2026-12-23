package com.picturecreate.doccanvas.service;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.springframework.stereotype.Component;

/**
 * 登录失败锁定：同一邮箱 15 分钟内连续失败 5 次后拒绝继续尝试（429），
 * 登录成功后清空失败记录。单实例内存实现，与 README 的单实例部署假设一致。
 */
@Component
public class LoginAttemptGuard {

    private static final int MAX_FAILURES = 5;
    private static final long WINDOW_MS = 15 * 60_000L;

    private final LongSupplier clock;
    private final Map<String, ArrayDeque<Long>> failures = new ConcurrentHashMap<>();

    public LoginAttemptGuard() {
        this(System::currentTimeMillis);
    }

    /** 供单元测试注入可控时钟 */
    LoginAttemptGuard(LongSupplier clock) {
        this.clock = clock;
    }

    public void assertNotLocked(String normalizedEmail) {
        ArrayDeque<Long> attempts = failures.get(normalizedEmail);
        if (attempts == null) {
            return;
        }
        synchronized (attempts) {
            prune(attempts, clock.getAsLong() - WINDOW_MS);
            if (attempts.size() >= MAX_FAILURES) {
                throw new RateLimitException("登录失败次数过多，请 15 分钟后再试");
            }
        }
    }

    public void recordFailure(String normalizedEmail) {
        long now = clock.getAsLong();
        ArrayDeque<Long> attempts = failures.computeIfAbsent(normalizedEmail, ignored -> new ArrayDeque<>());
        synchronized (attempts) {
            prune(attempts, now - WINDOW_MS);
            attempts.addLast(now);
        }
    }

    public void reset(String normalizedEmail) {
        failures.remove(normalizedEmail);
    }

    private void prune(ArrayDeque<Long> attempts, long cutoff) {
        while (!attempts.isEmpty() && attempts.peekFirst() <= cutoff) {
            attempts.pollFirst();
        }
    }
}
