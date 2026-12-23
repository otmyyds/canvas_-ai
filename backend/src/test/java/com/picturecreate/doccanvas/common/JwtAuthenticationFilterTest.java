package com.picturecreate.doccanvas.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import com.picturecreate.doccanvas.domain.UserAccount;
import com.picturecreate.doccanvas.repository.UserAccountRepository;

@ExtendWith(MockitoExtension.class)
@DisplayName("JWT 过滤器令牌版本校验")
class JwtAuthenticationFilterTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Mock
    private UserAccountRepository userAccountRepository;

    private final JwtService jwtService = new JwtService(SECRET);

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private UserAccount user(int tokenVersion) {
        UserAccount user = new UserAccount("alice@test.com", "Alice");
        ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
        for (int i = 0; i < tokenVersion; i++) {
            user.bumpTokenVersion();
        }
        return user;
    }

    private void runFilter(MockHttpServletRequest request) throws Exception {
        new JwtAuthenticationFilter(jwtService, userAccountRepository)
                .doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
    }

    @Test
    @DisplayName("tokenVersion 一致的访问令牌通过，旧令牌被拒绝")
    void tokenVersionMustMatch() throws Exception {
        UserAccount current = user(2);
        UUID userId = current.getId();
        given(userAccountRepository.findById(userId)).willReturn(Optional.of(current));

        MockHttpServletRequest valid = new MockHttpServletRequest("GET", "/api/boards");
        valid.addHeader("Authorization", "Bearer " + jwtService.generateAccessToken(userId, "alice@test.com", 2));
        runFilter(valid);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();

        SecurityContextHolder.clearContext();
        MockHttpServletRequest stale = new MockHttpServletRequest("GET", "/api/boards");
        stale.addHeader("Authorization", "Bearer " + jwtService.generateAccessToken(userId, "alice@test.com", 1));
        runFilter(stale);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    @DisplayName("只有内容直链允许 query token，普通接口不接受 query token")
    void queryTokenOnlyForContentPaths() throws Exception {
        UserAccount current = user(0);
        UUID userId = current.getId();
        given(userAccountRepository.findById(userId)).willReturn(Optional.of(current));
        String token = jwtService.generateAccessToken(userId, "alice@test.com", 0);

        MockHttpServletRequest content = new MockHttpServletRequest("GET",
                "/api/boards/" + UUID.randomUUID() + "/assets/" + UUID.randomUUID() + "/content");
        content.setParameter("token", token);
        runFilter(content);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();

        SecurityContextHolder.clearContext();
        MockHttpServletRequest normal = new MockHttpServletRequest("GET", "/api/boards");
        normal.setParameter("token", token);
        runFilter(normal);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
}
