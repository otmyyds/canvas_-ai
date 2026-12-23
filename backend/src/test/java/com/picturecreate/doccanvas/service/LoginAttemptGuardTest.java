package com.picturecreate.doccanvas.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("登录失败次数锁定")
class LoginAttemptGuardTest {

    @Test
    @DisplayName("15 分钟内连续失败 5 次后锁定，成功登录可重置")
    void lockAfterFiveFailures() {
        AtomicLong now = new AtomicLong(10_000L);
        LoginAttemptGuard guard = new LoginAttemptGuard(now::get);
        String email = "alice@test.com";

        for (int i = 0; i < 5; i++) {
            assertThatCode(() -> guard.assertNotLocked(email)).doesNotThrowAnyException();
            guard.recordFailure(email);
        }
        assertThatThrownBy(() -> guard.assertNotLocked(email))
                .isInstanceOf(RateLimitException.class)
                .hasMessageContaining("登录失败次数过多");

        guard.reset(email);
        assertThatCode(() -> guard.assertNotLocked(email)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("超过 15 分钟窗口后自动解除锁定")
    void unlockAfterWindow() {
        AtomicLong now = new AtomicLong(10_000L);
        LoginAttemptGuard guard = new LoginAttemptGuard(now::get);
        String email = "bob@test.com";
        for (int i = 0; i < 5; i++) {
            guard.recordFailure(email);
        }
        assertThatThrownBy(() -> guard.assertNotLocked(email)).isInstanceOf(RateLimitException.class);

        now.addAndGet(15 * 60_000L + 1L);
        assertThatCode(() -> guard.assertNotLocked(email)).doesNotThrowAnyException();
    }
}
