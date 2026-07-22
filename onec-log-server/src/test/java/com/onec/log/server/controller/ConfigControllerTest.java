package com.onec.log.server.controller;

import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.dto.ConfigDto;
import com.onec.log.server.service.ConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ConfigControllerTest {

    @Mock
    private ConfigService configService;

    @Mock
    private AuditLogger auditLogger;

    private ConfigController configController;

    @BeforeEach
    void setUp() {
        configController = new ConfigController(configService, auditLogger);
    }

    @Test
    void getConfig_ShouldReturnConfigDto() {
        var dto = new ConfigDto();
        dto.setPortion(100);
        dto.setLogFolder("/path/to/log");
        dto.setLogLevels(Map.of("com.onec.log", "INFO"));
        when(configService.getConfig()).thenReturn(dto);

        ResponseEntity<ConfigDto> response = configController.getConfig();

        assertEquals(200, response.getStatusCode().value());
        ConfigDto body = response.getBody();
        assertEquals(100, body.getPortion());
        assertEquals("/path/to/log", body.getLogFolder());
        assertEquals("INFO", body.getLogLevels().get("com.onec.log"));
    }

    @Test
    void updateConfig_ShouldDelegateToConfigService() {
        ConfigDto newConfig = new ConfigDto();
        newConfig.setLogFolder("/new/path");
        newConfig.setPortion(200);
        newConfig.setReadingTimeout(300);
        newConfig.setLoadArchive(true);
        newConfig.setTimeZone("UTC");
        newConfig.setLogLevels(Map.of("com.onec.log", "DEBUG"));

        ResponseEntity<ConfigDto> response = configController.updateConfig(newConfig, null, null);

        assertEquals(200, response.getStatusCode().value());
        verify(configService).save(newConfig);
        verify(auditLogger).logSuccess(null, null, "UPDATE_LOG_LEVELS", "com.onec.log=DEBUG");
        verify(auditLogger).logSuccess(null, null, "UPDATE_CONFIG", "application");
    }

    @ParameterizedTest
    @CsvSource({
            "com.onec.log,   INVALID",
            "org.springframework, DEBUG",
            "com.onec.log,   OFF"
    })
    void updateConfig_ShouldRejectInvalidLogConfig(String logger, String level) {
        ConfigDto newConfig = new ConfigDto();
        newConfig.setLogLevels(Map.of(logger, level));

        var ex = assertThrows(ResponseStatusException.class,
                () -> configController.updateConfig(newConfig, null, null));

        assertEquals(400, ex.getStatusCode().value());
        verify(configService, never()).save(any());
    }
}
