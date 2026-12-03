package com.onec.log.server.controller;

import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies that all Thymeleaf templates render without errors.
 * Catches template processing issues (broken fragments, missing variables,
 * incompatible dialect versions) at build time rather than in production.
 */
@SpringBootTest
class TemplateRenderingTest {

    @Autowired
    private WebApplicationContext context;

    private MockMvc mockMvc;

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        Configuration configuration() {
            return mock(Configuration.class);
        }

        @Bean
        @Primary
        ExportersManager exportersManager() {
            return mock(ExportersManager.class);
        }
    }

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders
                .webAppContextSetup(context)
                .apply(springSecurity())
                .build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/health", "/user"})
    @WithMockUser(roles = "USER")
    void userPages_renderWithoutErrors(String path) throws Exception {
        mockMvc.perform(get(path))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/html"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/storages", "/users", "/exporters", "/settings"})
    @WithMockUser(roles = "ADMIN")
    void adminPages_renderWithoutErrors(String path) throws Exception {
        mockMvc.perform(get(path))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/html"));
    }

    /**
     * Индикатор канала статуса приезжает в шапку через слот `extra` фрагмента `page-header`.
     * Одного статуса 200 мало: неверно разрешённое фрагментное выражение подставляет пустоту,
     * страница остаётся валидной, а индикатор молча пропадает — ровно то молчание, против
     * которого он и заведён.
     */
    @Test
    @WithMockUser(roles = "USER")
    void dashboard_rendersChannelIndicator() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"channelBadge\"")));
    }

    /**
     * `/actuator/prometheus` требует роли ADMIN, поэтому обычному пользователю ссылка на него
     * вела бы в 403 — её не должно быть в разметке.
     */
    @Test
    @WithMockUser(roles = "USER")
    void healthPage_hidesPrometheusLinkFromPlainUser() throws Exception {
        mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("/actuator/prometheus"))));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void healthPage_showsPrometheusLinkToAdmin() throws Exception {
        mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/actuator/prometheus")));
    }
}
