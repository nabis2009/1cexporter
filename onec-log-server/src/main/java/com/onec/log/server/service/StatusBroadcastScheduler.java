package com.onec.log.server.service;

import com.onec.log.server.dto.StatusDto;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * Periodically broadcasts export status to connected WebSocket clients.
 *
 * <p>Sends status updates every 2 seconds to {@code /topic/status}
 * only when there are active WebSocket sessions.
 */
@Component
public class StatusBroadcastScheduler {

    private final SimpMessagingTemplate messagingTemplate;
    private final ExportStatusService exportStatusService;
    private final WebSocketSessionTracker sessionTracker;

    public StatusBroadcastScheduler(SimpMessagingTemplate messagingTemplate,
                                    ExportStatusService exportStatusService,
                                    WebSocketSessionTracker sessionTracker) {
        this.messagingTemplate = Objects.requireNonNull(messagingTemplate);
        this.exportStatusService = Objects.requireNonNull(exportStatusService);
        this.sessionTracker = Objects.requireNonNull(sessionTracker);
    }

    @Scheduled(fixedRate = 2000)
    public void sendStatusUpdate() {
        if (!sessionTracker.hasActiveSessions()) {
            return;
        }
        StatusDto status = exportStatusService.getStatus();
        messagingTemplate.convertAndSend("/topic/status", status);
    }
}
