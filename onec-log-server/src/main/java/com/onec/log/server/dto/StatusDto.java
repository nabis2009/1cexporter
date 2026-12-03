package com.onec.log.server.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Value;

import java.util.List;

/**
 * Immutable status snapshot.
 *
 * <p>{@code @Value} rather than {@code @Data} on purpose: {@link com.onec.log.server.service.ExportStatusService}
 * memoises one instance and hands the same object to both the WebSocket broadcaster and
 * {@code GET /api/status}. Both only serialise it, but with setters that is a convention rather than
 * a guarantee — this way the compiler enforces it.
 */
@Value
@Builder
@AllArgsConstructor
public class StatusDto {
    private String status;
    private double progress;
    private long processedEvents;
    private double eventsPerSecond;
    private long lostEvents;
    private int activeExporters;
    private int totalExporters;
    private int waitingExporters;
    /**
     * Сколько экспортёров сейчас в отказе — срез, а не корзина: экспортёр, чей цикл не вышел,
     * считается и здесь, и в {@link #activeExporters}. См. врезку в {@code docs/API.md}.
     */
    private int failingExporters;
    /** Число наблюдателей кластеров, у которых последнее чтение 1CV8Clst.lst завершилось сбоем (#162). */
    private int watchersReadFailed;
    private String lastError;
    private List<ExporterStatusDto> exporters;
}
