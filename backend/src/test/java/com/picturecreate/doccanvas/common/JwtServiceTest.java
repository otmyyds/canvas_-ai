package com.picturecreate.doccanvas.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("JWT 令牌版本与类型校验")
class JwtServiceTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private final JwtService jwtService = new JwtService(SECRET);

    @Test
    @DisplayName("access/refresh 解析出用户 id 与 tokenVersion，且不能互用")
    void parseTokens() {
        UUID userId = UUID.randomUUID();
        String access = jwtService.generateAccessToken(userId, "alice@test.com", 3);
        String refresh = jwtService.generateRefreshToken(userId, 3);

        JwtService.TokenClaims accessClaims = jwtService.parseAccessToken(access);
        assertThat(accessClaims).isNotNull();
        assertThat(accessClaims.userId()).isEqualTo(userId);
        assertThat(accessClaims.tokenVersion()).isEqualTo(3);

        JwtService.TokenClaims refreshClaims = jwtService.parseRefreshToken(refresh);
        assertThat(refreshClaims).isNotNull();
        assertThat(refreshClaims.userId()).isEqualTo(userId);
        assertThat(refreshClaims.tokenVersion()).isEqualTo(3);

        assertThat(jwtService.parseAccessToken(refresh)).isNull();
        assertThat(jwtService.parseRefreshToken(access)).isNull();
    }

    @Test
    @DisplayName("篡改或非法令牌解析返回 null")
    void invalidTokens() {
        UUID userId = UUID.randomUUID();
        String access = jwtService.generateAccessToken(userId, "alice@test.com", 0);
        assertThat(jwtService.parseAccessToken(access + "x")).isNull();
        assertThat(jwtService.parseAccessToken("")).isNull();
        assertThat(jwtService.parseRefreshToken("not-a-jwt")).isNull();
    }

    @Test
    @DisplayName("缺少密钥或长度不足时启动失败")
    void rejectsBadSecret() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new JwtService(""))
                .isInstanceOf(IllegalStateException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new JwtService("abcd"))
                .isInstanceOf(IllegalStateException.class);
    }
}
