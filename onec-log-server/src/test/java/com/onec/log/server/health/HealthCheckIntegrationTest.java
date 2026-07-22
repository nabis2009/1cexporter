package com.onec.log.server.health;

import com.onec.log.manager.ExportersManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "management.endpoint.health.show-details=always")
@DisplayName("Health Check Actuator Integration Tests")
class HealthCheckIntegrationTest {

    @Autowired
    private WebApplicationContext context;

    private MockMvc mockMvc;

    @MockitoBean
    private ExportersManager exportersManager;

    @BeforeEach
    void setup() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(this.context).build();
    }

    @Nested
    @DisplayName("GET /actuator/health")
    class HealthEndpoint {

        @Test
        @DisplayName("should return UP when exporters are running")
        void healthCheckShouldReturnUpWhenExportersRunning() throws Exception {
            when(exportersManager.isRunning()).thenReturn(true);
            when(exportersManager.getActiveExportersCount()).thenReturn(5);

            mockMvc.perform(get("/actuator/health"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"))
                    .andExpect(jsonPath("$.components.exporters.details.activeExporters").value(5));
        }

        @Test
        @DisplayName("should return DOWN when exporters are not running")
        void healthCheckShouldReturnDownWhenExportersNotRunning() throws Exception {
            when(exportersManager.isRunning()).thenReturn(false);

            mockMvc.perform(get("/actuator/health"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.status").value("DOWN"))
                    .andExpect(jsonPath("$.components.exporters.status").value("DOWN"));
        }

        @Test
        @DisplayName("should not include ClickHouse component when disabled")
        void shouldNotIncludeClickHouseComponentWhenDisabled() throws Exception {
            when(exportersManager.isRunning()).thenReturn(true);
            when(exportersManager.getActiveExportersCount()).thenReturn(0);

            mockMvc.perform(get("/actuator/health"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.components.clickHouse").doesNotExist());
        }

        @Test
        @DisplayName("should not include ElasticSearch component when disabled")
        void shouldNotIncludeElasticSearchComponentWhenDisabled() throws Exception {
            when(exportersManager.isRunning()).thenReturn(true);
            when(exportersManager.getActiveExportersCount()).thenReturn(0);

            mockMvc.perform(get("/actuator/health"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.components.elasticSearch").doesNotExist());
        }
    }

    @Nested
    @DisplayName("GET /actuator/health/liveness")
    class LivenessProbe {

        @Test
        @DisplayName("should always return UP for liveness")
        void livenessCheckShouldReturnUp() throws Exception {
            mockMvc.perform(get("/actuator/health/liveness"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"));
        }
    }

    @Nested
    @DisplayName("GET /actuator/health/readiness")
    class ReadinessProbe {

        @Test
        @DisplayName("should return application readiness status")
        void readinessCheckShouldReturnStatus() throws Exception {
            mockMvc.perform(get("/actuator/health/readiness"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").exists());
        }
    }
}
