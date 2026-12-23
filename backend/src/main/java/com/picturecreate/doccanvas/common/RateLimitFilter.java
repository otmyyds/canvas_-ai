package com.picturecreate.doccanvas.common;

import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 接口入口限流：按客户端 IP + 接口策略做滑动窗口限制，超限返回 429 JSON。
 * 只信任 request.getRemoteAddr()，不读取可被伪造的 X-Forwarded-For。
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final List<Policy> POLICIES = List.of(
            new Policy("POST", Pattern.compile("^/api/auth/login$"), "auth-login", 30, 60_000L),
            new Policy("POST", Pattern.compile("^/api/auth/register$"), "auth-register", 5, 3_600_000L),
            new Policy("POST", Pattern.compile("^/api/auth/refresh$"), "auth-refresh", 60, 60_000L),
            new Policy("POST", Pattern.compile("^/api/auth/logout$"), "auth-logout", 30, 60_000L),
            new Policy("ANY", Pattern.compile("^/api/share/.*"), "share", 300, 60_000L),
            new Policy("POST", Pattern.compile("^/api/setup/admin$"), "setup-admin", 10, 60_000L),
            new Policy("ANY", Pattern.compile("^/api/setup/status$"), "setup-status", 60, 60_000L));

    private final RateLimiter rateLimiter;

    public RateLimitFilter(RateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String uri = request.getRequestURI();
        String method = request.getMethod();
        for (Policy policy : POLICIES) {
            if (!"ANY".equals(policy.method()) && !policy.method().equalsIgnoreCase(method)) {
                continue;
            }
            if (!policy.path().matcher(uri).matches()) {
                continue;
            }
            String ip = request.getRemoteAddr() == null ? "unknown" : request.getRemoteAddr();
            if (!rateLimiter.tryAcquire(policy.name() + ":" + ip, policy.limit(), policy.windowMs())) {
                response.setStatus(429);
                response.setContentType("application/json;charset=utf-8");
                response.getWriter().write("{\"code\":429,\"message\":\"请求过于频繁，请稍后再试\",\"data\":null}");
                return;
            }
            break;
        }
        chain.doFilter(request, response);
    }

    private record Policy(String method, Pattern path, String name, int limit, long windowMs) {
    }
}
