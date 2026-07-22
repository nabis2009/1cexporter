package com.onec.log.server.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EventLogEntryDto {
    private String dateTime;
    private String level;
    private String event;
    private String module;
    private String user;
    private String status;
    private String comment;
}
