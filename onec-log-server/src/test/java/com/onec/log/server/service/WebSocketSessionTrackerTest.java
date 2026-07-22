package com.onec.log.server.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.GenericMessage;
import org.springframework.web.socket.messaging.SessionConnectedEvent;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class WebSocketSessionTrackerTest {

    private WebSocketSessionTracker tracker;

    @BeforeEach
    void setUp() {
        tracker = new WebSocketSessionTracker();
    }

    @Test
    void initialState_noActiveSessions() {
        assertFalse(tracker.hasActiveSessions());
        assertEquals(0, tracker.getActiveSessionCount());
    }

    @Test
    void handleSessionConnected_incrementsCount() {
        tracker.handleSessionConnected(createConnectedEvent("session-1"));

        assertTrue(tracker.hasActiveSessions());
        assertEquals(1, tracker.getActiveSessionCount());
    }

    @Test
    void handleSessionDisconnect_decrementsCount() {
        tracker.handleSessionConnected(createConnectedEvent("session-1"));
        tracker.handleSessionDisconnect(createDisconnectEvent("session-1"));

        assertFalse(tracker.hasActiveSessions());
        assertEquals(0, tracker.getActiveSessionCount());
    }

    @Test
    void multipleSessions_trackedCorrectly() {
        tracker.handleSessionConnected(createConnectedEvent("session-1"));
        tracker.handleSessionConnected(createConnectedEvent("session-2"));
        tracker.handleSessionConnected(createConnectedEvent("session-3"));

        assertEquals(3, tracker.getActiveSessionCount());
        assertTrue(tracker.hasActiveSessions());

        tracker.handleSessionDisconnect(createDisconnectEvent("session-2"));

        assertEquals(2, tracker.getActiveSessionCount());
        assertTrue(tracker.hasActiveSessions());
    }

    @Test
    void disconnectWithNoConnections_doesNotGoNegative() {
        tracker.handleSessionDisconnect(createDisconnectEvent("session-1"));

        assertEquals(0, tracker.getActiveSessionCount());
        assertFalse(tracker.hasActiveSessions());
    }

    @Test
    void multipleDisconnects_doesNotGoNegative() {
        tracker.handleSessionConnected(createConnectedEvent("session-1"));

        tracker.handleSessionDisconnect(createDisconnectEvent("session-1"));
        tracker.handleSessionDisconnect(createDisconnectEvent("session-1"));
        tracker.handleSessionDisconnect(createDisconnectEvent("session-1"));

        assertEquals(0, tracker.getActiveSessionCount());
    }

    private SessionConnectedEvent createConnectedEvent(String sessionId) {
        Message<byte[]> message = new GenericMessage<>(
                new byte[0],
                Map.of("simpSessionId", sessionId)
        );
        return new SessionConnectedEvent(this, message);
    }

    @Test
    void concurrentConnect_threadSafe() throws Exception {
        int threads = 100;
        var latch = new CountDownLatch(threads);
        var executor = Executors.newFixedThreadPool(threads);

        for (int i = 0; i < threads; i++) {
            int index = i;
            executor.submit(() -> {
                try {
                    tracker.handleSessionConnected(createConnectedEvent("session-" + index));
                } finally {
                    latch.countDown();
                }
            });
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals(threads, tracker.getActiveSessionCount());
        executor.shutdown();
    }

    @Test
    void concurrentConnectAndDisconnect_threadSafe() throws Exception {
        int threads = 100;
        // Pre-connect all sessions
        for (int i = 0; i < threads; i++) {
            tracker.handleSessionConnected(createConnectedEvent("session-" + i));
        }
        assertEquals(threads, tracker.getActiveSessionCount());

        var latch = new CountDownLatch(threads);
        var executor = Executors.newFixedThreadPool(threads);

        for (int i = 0; i < threads; i++) {
            int index = i;
            executor.submit(() -> {
                try {
                    tracker.handleSessionDisconnect(createDisconnectEvent("session-" + index));
                } finally {
                    latch.countDown();
                }
            });
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals(0, tracker.getActiveSessionCount());
        assertFalse(tracker.hasActiveSessions());
        executor.shutdown();
    }

    private SessionDisconnectEvent createDisconnectEvent(String sessionId) {
        Message<byte[]> message = new GenericMessage<>(
                new byte[0],
                Map.of("simpSessionId", sessionId)
        );
        return new SessionDisconnectEvent(this, message, sessionId, null);
    }
}
