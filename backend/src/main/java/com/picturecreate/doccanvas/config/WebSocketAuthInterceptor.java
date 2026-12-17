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
import com.picturecreate.doccanvas.repository.BoardRepository;

/**
 * WebSocket/STOMP 认证与订阅鉴权。
 * CONNECT 必须携带 Authorization: Bearer <accessToken>；
 * SUBSCRIBE 只允许订阅当前用户拥有的画布任务 topic。
 */
@Component
@Profile("!lite")
public class WebSocketAuthInterceptor implements ChannelInterceptor {

    private static final Pattern BOARD_TOPIC = Pattern.compile("^/topic/boards/([0-9a-fA-F-]{36})/tasks(?:/[0-9a-fA-F-]{36})?$");

    private final JwtService jwtService;
    private final BoardRepository boardRepository;

    public WebSocketAuthInterceptor(JwtService jwtService, BoardRepository boardRepository) {
        this.jwtService = jwtService;
        this.boardRepository = boardRepository;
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
        }
        return message;
    }

    private void authenticate(StompHeaderAccessor accessor) {
        String header = accessor.getFirstNativeHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            throw new MessagingException("WebSocket 未认证");
        }
        UUID userId = jwtService.parseAccessToken(header.substring(7));
        if (userId == null) {
            throw new MessagingException("WebSocket 登录已过期");
        }
        var authentication = new UsernamePasswordAuthenticationToken(
                userId, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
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
