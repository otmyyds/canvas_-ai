package com.picturecreate.doccanvas.service;

import java.util.UUID;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.picturecreate.doccanvas.repository.UserAccountRepository;

import jakarta.servlet.http.HttpServletRequest;

@Service
public class CurrentUserService {

    private static final Logger log = LoggerFactory.getLogger(CurrentUserService.class);

    private final UserAccountRepository userAccountRepository;

    public CurrentUserService(UserAccountRepository userAccountRepository) {
        this.userAccountRepository = userAccountRepository;
    }

    /**
     * 只接受验签后的 JWT 认证用户。
     * 请求头兜底（X-User-Email / demo@example.com）已删除：正常业务页面必须先登录，
     * 否则这里直接返回未认证，避免被伪造请求头冒充。
     */
    @Transactional
    public CurrentUser resolve(HttpServletRequest request) {
        CurrentUser authenticated = authenticatedUser();
        if (authenticated == null) {
            throw new UnauthorizedException("未登录或登录已过期");
        }
        log.debug("通过 JWT 解析用户：userId={}", authenticated.id());
        return authenticated;
    }

    /**
     * 从 SecurityContext 读取 JWT 认证用户（principal 为 userId）。
     * 不加 @Transactional：private 方法上的注解不会被 Spring 代理识别（且它只被 resolve() 调用，
     * 实际运行在 resolve() 的事务里，加在这里纯属误导）。
     */
    private CurrentUser authenticatedUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        Object principal = authentication.getPrincipal();
        if (!(principal instanceof UUID userId)) {
            return null;
        }
        return userAccountRepository.findById(userId)
                .map(user -> new CurrentUser(user.getId(), user.getEmail(), user.getDisplayName()))
                .orElse(null);
    }
}
