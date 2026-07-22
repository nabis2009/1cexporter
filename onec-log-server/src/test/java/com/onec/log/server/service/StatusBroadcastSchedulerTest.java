package com.onec.log.server.service;

import com.onec.log.server.dto.StatusDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class StatusBroadcastSchedulerTest {

    @Mock
    private SimpMessagingTemplate messagingTemplate;

    @Mock
    private ExportStatusService exportStatusService;

    @Mock
    private WebSocketSessionTracker sessionTracker;

    private StatusBroadcastScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new StatusBroadcastScheduler(messagingTemplate, exportStatusService, sessionTracker);
    }

    @Test
    void sendStatusUpdate_ShouldBroadcastWhenSessionsActive() {
        StatusDto mockStatus = StatusDto.builder().status("RUNNING").build();
        when(sessionTracker.hasActiveSessions()).thenReturn(true);
        when(exportStatusService.getStatus()).thenReturn(mockStatus);

        scheduler.sendStatusUpdate();

        verify(messagingTemplate).convertAndSend("/topic/status", mockStatus);
    }

    @Test
    void sendStatusUpdate_ShouldNotBroadcastWhenNoActiveSessions() {
        when(sessionTracker.hasActiveSessions()).thenReturn(false);

        scheduler.sendStatusUpdate();

        verify(messagingTemplate, never()).convertAndSend(anyString(), any(StatusDto.class));
        verify(exportStatusService, never()).getStatus();
    }
}
