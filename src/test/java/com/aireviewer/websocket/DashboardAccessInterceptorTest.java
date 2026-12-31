package com.aireviewer.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;

import com.aireviewer.config.AuditProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;

class DashboardAccessInterceptorTest {

    private static final String KEY = "s3cret";

    private final Map<String, Object> session = new HashMap<>();
    private final DashboardAccessInterceptor interceptor =
            new DashboardAccessInterceptor(new AuditProperties(KEY));

    private Message<byte[]> frame(StompCommand command, String key) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setSessionAttributes(session);
        if (key != null) {
            accessor.setNativeHeader(AuditProperties.API_KEY_HEADER, key);
        }
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    @Test
    void a_client_with_the_key_may_connect_and_subscribe() {
        Message<byte[]> connect = frame(StompCommand.CONNECT, KEY);
        Message<byte[]> subscribe = frame(StompCommand.SUBSCRIBE, null);

        assertThat(interceptor.preSend(connect, null)).isSameAs(connect);
        assertThat(interceptor.preSend(subscribe, null)).isSameAs(subscribe);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "wrong")
    void a_client_without_the_key_is_refused(String key) {
        assertThatThrownBy(() -> interceptor.preSend(frame(StompCommand.CONNECT, key), null))
                .isInstanceOf(MessageDeliveryException.class);
        assertThatThrownBy(() -> interceptor.preSend(frame(StompCommand.SUBSCRIBE, null), null))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void nobody_gets_in_while_no_key_is_configured() {
        var unconfigured = new DashboardAccessInterceptor(new AuditProperties(""));

        assertThatThrownBy(() -> unconfigured.preSend(frame(StompCommand.CONNECT, ""), null))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void clients_cannot_send_events_even_when_authorized() {
        interceptor.preSend(frame(StompCommand.CONNECT, KEY), null);

        assertThatThrownBy(() -> interceptor.preSend(frame(StompCommand.SEND, null), null))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void disconnecting_and_heartbeats_are_always_allowed() {
        Message<byte[]> disconnect = frame(StompCommand.DISCONNECT, null);
        Message<byte[]> heartbeat = MessageBuilder.withPayload(new byte[0]).build();

        assertThat(interceptor.preSend(disconnect, null)).isSameAs(disconnect);
        assertThat(interceptor.preSend(heartbeat, null)).isSameAs(heartbeat);
    }
}
