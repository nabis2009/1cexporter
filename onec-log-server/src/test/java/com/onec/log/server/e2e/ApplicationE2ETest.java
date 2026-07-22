package com.onec.log.server.e2e;

import tools.jackson.databind.json.JsonMapper;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.ConfigDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.nio.file.Path;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
class ApplicationE2ETest {

    private static final Path APP_TEMP_DIR = Path.of("target/e2e-temp-app-" + System.currentTimeMillis()).toAbsolutePath();

    @DynamicPropertySource
    static void dynamicProperties(DynamicPropertyRegistry registry) {
        registry.add("onec.log.server.config-file", () -> APP_TEMP_DIR.resolve("config.json").toString());
    }

    @Autowired
    private WebApplicationContext context;

    private JsonMapper objectMapper = new JsonMapper();

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        public ExportersManager exportersManager() {
            return Mockito.mock(ExportersManager.class);
        }
    }

    @Test
    void testGetStatus() throws Exception {
        mockMvc.perform(get("/api/status"))
                .andExpect(status().isOk());
    }

    @Test
    void testConfigLifecycle() throws Exception {
        // 1. Get initial config
        mockMvc.perform(get("/api/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.portion").exists());

        // 2. Update config
        ConfigDto newConfig = new ConfigDto();
        newConfig.setPortion(150);
        newConfig.setWritingMaxDop(2);
        newConfig.setCollectedFactor(2);
        newConfig.setLogFolder("/tmp/e2e-test-folder");
        newConfig.setTimeZone("UTC");
        newConfig.setReadingTimeout(30);
        newConfig.setLoadArchive(true);
        newConfig.setMaxConcurrentExporters(10);
        newConfig.setIdlePauseMs(500);
        newConfig.setLogRetentionDays(30);

        mockMvc.perform(post("/api/config")
                        .header("Origin", "http://localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(newConfig)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.logFolder").value("/tmp/e2e-test-folder"));

        // 3. Verify update
        mockMvc.perform(get("/api/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.portion").value(150))
                .andExpect(jsonPath("$.logFolder").value("/tmp/e2e-test-folder"));
    }
}
