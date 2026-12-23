package com.picturecreate.doccanvas.config;

import java.security.Principal;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.context.annotation.Profile;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.stereotype.Component;

import com.picturecreate.doccanvas.common.JwtService;
import com.picturecreate.doccanvas.domain.UserAccount;
import com.picturecreate.doccanvas.repository.BoardRepository;
import com.picturecreate.doccanvas.repository.UserAccountRepository;

/**
 * WebSocket/STOMP 认证与订阅鉴权。
 * CONNECT 必须携带 Authorization: Bearer <accessToken>；
 * SUBSCRIBE 只允许订阅当前用户拥有的画布任务 topic；
 * SEND 一律拒绝：当前项目没有客户端上行消息，任务事件只允许服务端 SimpMessagingTemplate 发布。
 */
@Component
@Profile("!lite")
public class WebSocketAuthInterceptor implements ChannelInterceptor {

    private static final Pattern BOARD_TOPIC = Pattern.compile("^/topic/boards/([0-9a-fA-F-]{36})/tasks(?:/[0-9a-fA-F-]{36})?$");

    private final JwtService jwtService;
    private final BoardRepository boardRepository;
    private final UserAccountRepository userAccountRepository;

    public WebSocketAuthInterceptor(JwtService jwtService, BoardRepository boardRepository,
            UserAccountRepository userAccountRepository) {
        this.jwtService = jwtService;
        this.boardRepository = boardRepository;
        this.userAccountRepository = userAccountRepository;
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null || accessor.getCommand() == null) {
            return message;
        }
        if (StompCommand.CONNECT.equals(accessor.getCommand())) {
            authenticate(accessor);
        } else if (StompCommand.SUBSCRIBE.equals(accessor.getCommand())) {
            authorizeSubscription(accessor);
        } else if (StompCommand.SEND.equals(accessor.getCommand())) {
            // 禁止任何客户端直接 SEND 到 /topic 等目的地，防止伪造任务事件
            throw new MessagingException("客户端不允许发送消息");
        }
        return message;
    }

    private void authenticate(StompHeaderAccessor accessor) {
        String header = accessor.getFirstNativeHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            throw new MessagingException("WebSocket 未认证");
        }
        JwtService.TokenClaims claims = jwtService.parseAccessToken(header.substring(7));
        if (claims == null) {
            throw new MessagingException("WebSocket 登录已过期");
        }
        UserAccount user = userAccountRepository.findById(claims.userId()).orElse(null);
        if (user == null || user.getTokenVersion() != claims.tokenVersion()) {
            throw new MessagingException("WebSocket 登录已失效");
        }
        var authentication = new UsernamePasswordAuthenticationToken(
                claims.userId(), null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        accessor.setUser(authentication);
    }

    private void authorizeSubscription(StompHeaderAccessor accessor) {
        Principal principal = accessor.getUser();
        if (!(principal instanceof Authentication authentication)
                || !(authentication.getPrincipal() instanceof UUID userId)) {
            throw new MessagingException("WebSocket 未认证");
        }
        String destination = accessor.getDestination();
        Matcher matcher = destination == null ? null : BOARD_TOPIC.matcher(destination);
        if (matcher == null || !matcher.matches()) {
            throw new MessagingException("不允许订阅该频道");
        }
        UUID boardId = UUID.fromString(matcher.group(1));
        if (boardRepository.findByIdAndOwnerId(boardId, userId).isEmpty()) {
            throw new MessagingException("无权订阅该画布");
        }
    }
}
