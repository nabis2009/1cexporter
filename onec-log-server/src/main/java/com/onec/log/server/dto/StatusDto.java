package com.onec.log.server.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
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
    private String lastError;
    private List<ExporterStatusDto> exporters;
}
