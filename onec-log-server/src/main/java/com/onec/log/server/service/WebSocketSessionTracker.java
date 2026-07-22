package com.onec.log.server.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.messaging.SessionConnectedEvent;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.util.concurrent.atomic.AtomicInteger;

@Service
public class WebSocketSessionTracker {

    private static final Logger log = LoggerFactory.getLogger(WebSocketSessionTracker.class);

    private final AtomicInteger activeSessionCount = new AtomicInteger(0);

    @EventListener
    public void handleSessionConnected(SessionConnectedEvent event) {
        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(event.getMessage());
        String sessionId = accessor.getSessionId();
        int count = activeSessionCount.incrementAndGet();
        log.debug("WebSocket session connected: sessionId={}, activeCount={}", sessionId, count);
    }

    @EventListener
    public void handleSessionDisconnect(SessionDisconnectEvent event) {
        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(event.getMessage());
        String sessionId = accessor.getSessionId();
        int count = activeSessionCount.updateAndGet(current -> Math.max(0, current - 1));
        log.debug("WebSocket session disconnected: sessionId={}, activeCount={}", sessionId, count);
    }

    public boolean hasActiveSessions() {
        return activeSessionCount.get() > 0;
    }

    public int getActiveSessionCount() {
        return activeSessionCount.get();
    }
}
