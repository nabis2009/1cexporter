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
public class EventLogPageDto {
    private List<EventLogEntryDto> items;
    private long totalItems;
    private int page;
    private int pageSize;
    private int totalPages;
}
