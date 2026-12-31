package com.aireviewer;

import java.lang.reflect.Type;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.aireviewer.config.AuditProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

/** A STOMP client that behaves like the dashboard page. */
class DashboardClient extends StompSessionHandlerAdapter implements AutoCloseable {

    private final WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
    private final List<String> stages = new CopyOnWriteArrayList<>();
    private volatile boolean subscribed;
    private volatile boolean refused;

    DashboardClient(int port, String key) {
        client.setMessageConverter(new MappingJackson2MessageConverter());
        StompHeaders connect = new StompHeaders();
        connect.set(AuditProperties.API_KEY_HEADER, key);
        client.connectAsync("ws://localhost:" + port + "/ws/websocket", new WebSocketHttpHeaders(), connect, this);
    }

    @Override
    public void afterConnected(StompSession session, StompHeaders headers) {
        session.subscribe("/topic/progress", this);
        subscribed = true;
    }

    @Override
    public Type getPayloadType(StompHeaders headers) {
        return JsonNode.class;
    }

    /** Receives progress events, and the ERROR frame that answers a wrong key. */
    @Override
    public void handleFrame(StompHeaders headers, Object payload) {
        if (headers.getSubscription() == null) {
            refused = true;
        } else {
            stages.add(((JsonNode) payload).get("stage").asText());
        }
    }

    boolean isSubscribed() {
        return subscribed;
    }

    boolean isRefused() {
        return refused;
    }

    List<String> stages() {
        return stages;
    }

    @Override
    public void close() {
        client.stop();
    }
}
