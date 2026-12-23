package com.picturecreate.doccanvas.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@DisplayName("接口入口限流过滤器")
class RateLimitFilterTest {

    @Test
    @DisplayName("注册接口第 6 次请求返回 429 统一 JSON")
    void registerRateLimited() throws Exception {
        RateLimitFilter filter = new RateLimitFilter(new RateLimiter());
        for (int i = 0; i < 5; i++) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/register");
            request.setRemoteAddr("10.0.0.8");
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(request, response, chain);
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
        }

        MockHttpServletRequest blocked = new MockHttpServletRequest("POST", "/api/auth/register");
        blocked.setRemoteAddr("10.0.0.8");
        MockHttpServletResponse blockedResponse = new MockHttpServletResponse();
        MockFilterChain blockedChain = new MockFilterChain();
        filter.doFilter(blocked, blockedResponse, blockedChain);

        assertThat(blockedResponse.getStatus()).isEqualTo(429);
        assertThat(blockedResponse.getContentType()).startsWith("application/json");
        assertThat(blockedResponse.getContentAsString()).contains("\"code\":429")
                .contains("请求过于频繁，请稍后再试");
        assertThat(blockedChain.getRequest()).isNull();
    }

    @Test
    @DisplayName("非限流接口直接放行")
    void unrelatedRequestPasses() throws Exception {
        RateLimitFilter filter = new RateLimitFilter(new RateLimiter());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/boards");
        request.setRemoteAddr("10.0.0.8");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isSameAs(request);
    }

    @Test
    @DisplayName("限流器默认构造可正常工作")
    void defaultLimiterConstructs() {
        RateLimiter limiter = new RateLimiter();
        assertThat(limiter.tryAcquire("k", 1, 60_000L)).isTrue();
        assertThat(limiter.tryAcquire("k", 1, 60_000L)).isFalse();
    }
}
