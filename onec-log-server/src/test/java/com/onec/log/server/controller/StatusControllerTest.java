package com.onec.log.server.controller;

import com.onec.log.server.dto.ExporterStatusDto;
import com.onec.log.server.dto.StatusDto;
import com.onec.log.server.service.ExportStatusService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

    @Test
    void getStatus_serializesLastExportAsIso8601UtcOrNull() throws Exception {
        Instant exportedAt = Instant.parse("2026-12-03T09:45:00Z");
        StatusDto snapshot = StatusDto.builder()
                .status("RUNNING")
                .exporters(List.of(
                        ExporterStatusDto.builder()
                                .key("/logs/db1")
                                .name("db1")
                                .status("RUNNING")
                                .lastExport(exportedAt)
                                .build(),
                        ExporterStatusDto.builder()
                                .key("/logs/db2")
                                .name("db2")
                                .status("WAITING")
                                .lastExport(null)
                                .build()))
                .build();
        when(exportStatusService.getStatus()).thenReturn(snapshot);

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(statusController).build();
        mockMvc.perform(get("/api/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exporters[0].lastExport").value("2026-12-03T09:45:00Z"))
                .andExpect(jsonPath("$.exporters[1].lastExport").value(nullValue()));
    }
}
