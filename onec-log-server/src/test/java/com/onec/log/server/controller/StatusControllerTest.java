package com.onec.log.server.controller;

import com.onec.log.server.dto.StatusDto;
import com.onec.log.server.service.ExportStatusService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StatusControllerTest {

    @Mock
    private ExportStatusService exportStatusService;

    private StatusController statusController;

    @BeforeEach
    void setUp() {
        statusController = new StatusController(exportStatusService);
    }

    @Test
    void getStatus_ShouldReturnStatusDto() {
        StatusDto mockStatus = StatusDto.builder()
                .status("RUNNING")
                .progress(0.5)
                .processedEvents(100)
                .build();

        when(exportStatusService.getStatus()).thenReturn(mockStatus);

        StatusDto result = statusController.getStatus();

        assertEquals("RUNNING", result.getStatus());
        assertEquals(0.5, result.getProgress());
    }
}
