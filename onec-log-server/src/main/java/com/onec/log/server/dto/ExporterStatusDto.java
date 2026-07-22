package com.onec.log.server.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ExporterStatusDto {
    private String key;
    private String name;
    private String status;
    private double queueFill;
    private double eventsPerSecond;
    private String storage;
    private String storageUrl;
    private String logPath;
    private int portion;
    private int writingMaxDop;
    private String lastExport;
    private String lastError;
}
