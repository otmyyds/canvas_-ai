package com.picturecreate.doccanvas.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

import com.picturecreate.doccanvas.common.JwtService;
import com.picturecreate.doccanvas.domain.Board;
import com.picturecreate.doccanvas.domain.UserAccount;
import com.picturecreate.doccanvas.repository.BoardRepository;
import com.picturecreate.doccanvas.repository.UserAccountRepository;

@ExtendWith(MockitoExtension.class)
@DisplayName("WebSocket STOMP 鉴权")
class WebSocketAuthInterceptorTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Mock
    private BoardRepository boardRepository;
    @Mock
    private UserAccountRepository userAccountRepository;

    private final JwtService jwtService = new JwtService(SECRET);

    private WebSocketAuthInterceptor interceptor() {
        return new WebSocketAuthInterceptor(jwtService, boardRepository, userAccountRepository);
    }

    private Message<byte[]> message(StompHeaderAccessor accessor) {
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    @Test
    @DisplayName("SEND 一律拒绝，防止客户端伪造任务事件")
    void sendRejected() {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.SEND);
        accessor.setDestination("/topic/boards/" + UUID.randomUUID() + "/tasks");
        Message<byte[]> message = message(accessor);

        assertThatThrownBy(() -> interceptor().preSend(message, null))
                .isInstanceOf(MessagingException.class)
                .hasMessageContaining("不允许发送消息");
    }

    @Test
    @DisplayName("CONNECT 校验 tokenVersion，旧令牌握手失败")
    void connectChecksTokenVersion() {
        UUID userId = UUID.randomUUID();
        UserAccount user = new UserAccount("alice@test.com", "Alice");
        ReflectionTestUtils.setField(user, "id", userId);
        user.bumpTokenVersion(); // tokenVersion = 1
        given(userAccountRepository.findById(userId)).willReturn(Optional.of(user));

        String staleToken = jwtService.generateAccessToken(userId, "alice@test.com", 0);
        StompHeaderAccessor staleAccessor = StompHeaderAccessor.create(StompCommand.CONNECT);
        staleAccessor.setNativeHeader("Authorization", "Bearer " + staleToken);
        Message<byte[]> staleMessage = message(staleAccessor);
        assertThatThrownBy(() -> interceptor().preSend(staleMessage, null))
                .isInstanceOf(MessagingException.class)
                .hasMessageContaining("登录已失效");

        String validToken = jwtService.generateAccessToken(userId, "alice@test.com", 1);
        StompHeaderAccessor validAccessor = StompHeaderAccessor.create(StompCommand.CONNECT);
        validAccessor.setNativeHeader("Authorization", "Bearer " + validToken);
        Message<byte[]> validMessage = message(validAccessor);
        interceptor().preSend(validMessage, null);
        assertThat(validAccessor.getUser()).isInstanceOf(UsernamePasswordAuthenticationToken.class);
    }

    @Test
    @DisplayName("SUBSCRIBE 只允许本人画布 topic")
    void subscribeChecksOwnership() {
        UUID userId = UUID.randomUUID();
        UUID boardId = UUID.randomUUID();
        StompHeaderAccessor denied = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        denied.setUser(new UsernamePasswordAuthenticationToken(userId, null));
        denied.setDestination("/topic/boards/" + boardId + "/tasks");
        given(boardRepository.findByIdAndOwnerId(boardId, userId)).willReturn(Optional.empty());
        Message<byte[]> deniedMessage = message(denied);
        assertThatThrownBy(() -> interceptor().preSend(deniedMessage, null))
                .isInstanceOf(MessagingException.class)
                .hasMessageContaining("无权订阅");

        StompHeaderAccessor allowed = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        allowed.setUser(new UsernamePasswordAuthenticationToken(userId, null));
        allowed.setDestination("/topic/boards/" + boardId + "/tasks");
        given(boardRepository.findByIdAndOwnerId(boardId, userId))
                .willReturn(Optional.of(new Board(userId, "画布")));
        Message<byte[]> allowedMessage = message(allowed);
        interceptor().preSend(allowedMessage, null);
    }
}
