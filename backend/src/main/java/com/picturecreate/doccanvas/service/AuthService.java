package com.picturecreate.doccanvas.service;

import java.util.Locale;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.picturecreate.doccanvas.api.dto.AuthDtos.AuthResponse;
import com.picturecreate.doccanvas.api.dto.AuthDtos.LoginRequest;
import com.picturecreate.doccanvas.api.dto.AuthDtos.RegisterRequest;
import com.picturecreate.doccanvas.api.dto.AuthDtos.UserInfo;
import com.picturecreate.doccanvas.common.JwtService;
import com.picturecreate.doccanvas.common.JwtService.TokenClaims;
import com.picturecreate.doccanvas.domain.UserAccount;
import com.picturecreate.doccanvas.repository.UserAccountRepository;

@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserAccountRepository userAccountRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final LoginAttemptGuard loginAttemptGuard;

    @Value("${app.features.registration-enabled:false}")
    private boolean registrationEnabled;

    public AuthService(UserAccountRepository userAccountRepository, PasswordEncoder passwordEncoder,
            JwtService jwtService, LoginAttemptGuard loginAttemptGuard) {
        this.userAccountRepository = userAccountRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.loginAttemptGuard = loginAttemptGuard;
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        if (!registrationEnabled) {
            throw new IllegalStateException("当前版本不支持注册");
        }
        return createUser(request);
    }

    /** 首次启动创建本地管理员：只在没有任何用户时允许调用，不受注册开关限制 */
    @Transactional
    public AuthResponse createInitialAdmin(RegisterRequest request) {
        if (userAccountRepository.count() > 0) {
            throw new IllegalStateException("系统已完成初始化");
        }
        return createUser(request);
    }

    private AuthResponse createUser(RegisterRequest request) {
        userAccountRepository.findByEmail(normalizeEmail(request.email()))
                .ifPresent(existing -> {
                    throw new IllegalStateException("该邮箱已被注册");
                });
        UserAccount user = new UserAccount(normalizeEmail(request.email()), request.displayName().trim());
        user.setPasswordHash(passwordEncoder.encode(request.password()));
        userAccountRepository.save(user);
        log.info("用户创建成功：userId={} email={}", user.getId(), user.getEmail());
        return buildResponse(user);
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest request) {
        String email = normalizeEmail(request.email());
        // 连续失败锁定放在查询用户和 BCrypt 之前，避免继续撞库消耗 CPU
        loginAttemptGuard.assertNotLocked(email);
        UserAccount user = userAccountRepository.findByEmail(email).orElse(null);
        if (user == null || user.getPasswordHash() == null
                || !passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            loginAttemptGuard.recordFailure(email);
            throw new IllegalStateException("邮箱或密码错误");
        }
        loginAttemptGuard.reset(email);
        log.info("用户登录成功：userId={} email={}", user.getId(), email);
        return buildResponse(user);
    }

    private String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    /** 刷新访问令牌：用户 id 只从验签通过的 refreshToken 中解析，不信任请求体里的用户标识 */
    @Transactional(readOnly = true)
    public AuthResponse refresh(String refreshToken) {
        TokenClaims claims = jwtService.parseRefreshToken(refreshToken);
        if (claims == null) {
            throw new IllegalStateException("刷新令牌无效或已过期");
        }
        UserAccount user = userAccountRepository.findById(claims.userId())
                .orElseThrow(() -> new IllegalStateException("用户不存在"));
        if (user.getTokenVersion() != claims.tokenVersion()) {
            throw new IllegalStateException("刷新令牌已失效，请重新登录");
        }
        log.info("刷新令牌：userId={}", claims.userId());
        return buildResponse(user);
    }

    /** 登出：递增 tokenVersion，使该用户所有已签发的访问令牌与刷新令牌立即失效 */
    @Transactional
    public void logout(CurrentUser user) {
        UserAccount account = userAccountRepository.findById(user.id())
                .orElseThrow(() -> new NotFoundException("用户不存在"));
        account.bumpTokenVersion();
        log.info("用户已登出：userId={}", user.id());
    }

    private AuthResponse buildResponse(UserAccount user) {
        String token = jwtService.generateAccessToken(user.getId(), user.getEmail(), user.getTokenVersion());
        String refreshToken = jwtService.generateRefreshToken(user.getId(), user.getTokenVersion());
        return new AuthResponse(token, refreshToken,
                new UserInfo(user.getEmail(), user.getDisplayName()));
    }
}
