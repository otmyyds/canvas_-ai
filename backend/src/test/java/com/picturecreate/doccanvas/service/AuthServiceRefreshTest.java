package com.picturecreate.doccanvas.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import com.picturecreate.doccanvas.api.dto.AuthDtos.RegisterRequest;
import com.picturecreate.doccanvas.common.JwtService;
import com.picturecreate.doccanvas.domain.UserAccount;
import com.picturecreate.doccanvas.repository.UserAccountRepository;

@ExtendWith(MockitoExtension.class)
@DisplayName("认证：刷新令牌版本、登出吊销与注册开关")
class AuthServiceRefreshTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Mock
    private UserAccountRepository userAccountRepository;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private LoginAttemptGuard loginAttemptGuard;

    private final JwtService jwtService = new JwtService(SECRET);
    private AuthService service;
    private UserAccount user;
    private final UUID userId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new AuthService(userAccountRepository, passwordEncoder, jwtService, loginAttemptGuard);
        user = new UserAccount("alice@test.com", "Alice");
        ReflectionTestUtils.setField(user, "id", userId);
        user.bumpTokenVersion(); // tokenVersion = 1
    }

    @Test
    @DisplayName("refresh：tokenVersion 一致时签发新令牌，旧版本刷新令牌被拒绝")
    void refreshChecksTokenVersion() {
        given(userAccountRepository.findById(userId)).willReturn(Optional.of(user));

        String valid = jwtService.generateRefreshToken(userId, 1);
        var response = service.refresh(valid);
        assertThat(response.token()).isNotBlank();
        assertThat(response.refreshToken()).isNotBlank();
        assertThat(jwtService.parseAccessToken(response.token()).tokenVersion()).isEqualTo(1);

        String stale = jwtService.generateRefreshToken(userId, 0);
        assertThatThrownBy(() -> service.refresh(stale))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("刷新令牌已失效");
    }

    @Test
    @DisplayName("logout 递增 tokenVersion，使已签发令牌全部失效")
    void logoutBumpsTokenVersion() {
        given(userAccountRepository.findById(userId)).willReturn(Optional.of(user));
        service.logout(new CurrentUser(userId, "alice@test.com", "Alice"));
        assertThat(user.getTokenVersion()).isEqualTo(2);
    }

    @Test
    @DisplayName("开放注册默认关闭")
    void registrationDisabledByDefault() {
        assertThatThrownBy(() -> service.register(new RegisterRequest("bob@test.com", "Bob", "secret123")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不支持注册");
        verify(userAccountRepository, never()).save(any());
    }
}
