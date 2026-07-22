package com.onec.log.server.config;

import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

@SpringBootTest
class SecurityConfigTest {

    @Autowired
    private WebApplicationContext context;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders
                .webAppContextSetup(context)
                .apply(springSecurity())
                .build();
    }

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        public Configuration configuration() {
            return mock(Configuration.class);
        }

        @Bean
        @Primary
        public ExportersManager exportersManager() {
            return mock(ExportersManager.class);
        }
    }

    @Test
    void shouldRequireAuthForApi() throws Exception {
        mockMvc.perform(get("/api/config"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void shouldAllowAdminAccessToApi() throws Exception {
        mockMvc.perform(get("/api/config"))
                .andExpect(status().isOk());
    }

    @Test
    @WithMockUser(roles = "USER")
    void shouldDenyNonAdminAccessToApi() throws Exception {
        mockMvc.perform(get("/api/config"))
                .andExpect(status().isForbidden());
    }

    @Test
    void shouldAllowCorsPreflight() throws Exception {
        // Using localhost:3000 which is in default allowed origins
        mockMvc.perform(options("/api/config")
                .header("Origin", "http://localhost:3000")
                .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isOk())
                .andExpect(header().exists("Access-Control-Allow-Origin"));
    }
    
    @Test
    @WithMockUser(roles = "USER")
    void shouldDenyUserAccessToStorages() throws Exception {
        mockMvc.perform(get("/api/storages"))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void shouldAllowAdminAccessToStorages() throws Exception {
        mockMvc.perform(get("/api/storages"))
                .andExpect(status().isOk());
    }

    @Test
    @WithMockUser(roles = "USER")
    void shouldDenyUserAccessToStoragesPage() throws Exception {
        mockMvc.perform(get("/storages"))
                .andExpect(status().isForbidden());
    }

    @Test
    void shouldMaskPasswordsInLogs() {
        Configuration config = new Configuration();
        config.setClickHouseConnectionString("jdbc:clickhouse://user:password@host:8123/db");
        String log = config.toString();
        assertTrue(log.contains("[PROTECTED]"), "Configuration toString should mask sensitive data. Actual: " + log);
        assertFalse(log.contains("password"), "Configuration toString should not contain password");
    }
}
