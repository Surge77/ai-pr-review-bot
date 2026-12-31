package com.aireviewer.websocket;

import java.util.Map;

import com.aireviewer.config.AuditProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.stereotype.Component;

/**
 * Admits only dashboard clients that present the API key when they connect, and
 * lets them do nothing but listen. Progress events name private repositories and
 * files, and a client that could send to {@code /topic} could fake them.
 */
@Component
@RequiredArgsConstructor
public class DashboardAccessInterceptor implements ChannelInterceptor {

    private static final String AUTHORIZED = "dashboard.authorized";

    private final AuditProperties properties;

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        StompCommand command = accessor == null ? null : accessor.getCommand();
        if (command == null) {
            return message; // heartbeat
        }
        switch (command) {
            case CONNECT, STOMP -> authorize(message, accessor);
            case SUBSCRIBE -> requireAuthorized(message, accessor);
            case UNSUBSCRIBE, DISCONNECT -> { }
            default -> throw new MessageDeliveryException(message, "The dashboard is read-only");
        }
        return message;
    }

    private void authorize(Message<?> message, StompHeaderAccessor accessor) {
        Map<String, Object> session = accessor.getSessionAttributes();
        if (session == null || !properties.accepts(accessor.getFirstNativeHeader(AuditProperties.API_KEY_HEADER))) {
            throw new MessageDeliveryException(message, "Invalid or missing API key");
        }
        session.put(AUTHORIZED, true);
    }

    private void requireAuthorized(Message<?> message, StompHeaderAccessor accessor) {
        Map<String, Object> session = accessor.getSessionAttributes();
        if (session == null || !session.containsKey(AUTHORIZED)) {
            throw new MessageDeliveryException(message, "Connect with an API key first");
        }
    }
}
