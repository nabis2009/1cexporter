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
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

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

    /**
     * Контракт #101: без {@code X-Requested-With: XMLHttpRequest} сервер отвечает на истёкший
     * сеанс вызовом Basic (браузер показывает нативное окно входа), а с ним — голым 401.
     */
    @Test
    void apiStatusWithXhrHeader_suppressesBasicAuthChallengeOnExpiredSession() throws Exception {
        mockMvc.perform(get("/api/status").header("Accept", "*/*"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("WWW-Authenticate"));

        mockMvc.perform(get("/api/status")
                        .header("Accept", "*/*")
                        .header("X-Requested-With", "XMLHttpRequest"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist("WWW-Authenticate"));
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

    /**
     * Позитивный контроль для теста ниже: эндпоинт вообще есть и отвечает.
     *
     * <p>Зелёный и до, и после правки — он страхует от вырождения соседа: ассерт «не 403»
     * зеленеет и от 404 «хендлера нет вообще». Роняет его снос {@code withSockJS()} в
     * {@code WebSocketConfig}.
     */
    @Test
    @WithMockUser
    void sockJsInfoEndpointIsReachableForAuthenticatedUser() throws Exception {
        mockMvc.perform(get("/ws-status/info"))
                .andExpect(status().isOk());
    }

    /**
     * Регрессия #46: POST-транспорт SockJS не должен отвергаться проверкой CSRF.
     *
     * <p>Ассерт именно «не 403», а не конкретный код: после правки SockJS отвечает 404 на
     * несуществующую сессию, и пиниться к его внутренностям незачем. С {@code @WithMockUser}
     * авторизация проходит, поэтому 403 может прийти только от {@code CsrfFilter}.
     */
    @Test
    @WithMockUser
    void sockJsPostTransportIsNotRejectedByCsrf() throws Exception {
        mockMvc.perform(post("/ws-status/000/" + UUID.randomUUID() + "/xhr_send")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("[\"CONNECT\\n\\n\"]"))
                .andExpect(result -> assertNotEquals(403, result.getResponse().getStatus(),
                        "POST-транспорт SockJS не должен отвергаться проверкой CSRF"));
    }

    /**
     * Guard: исключение из CSRF не открывает эндпоинт анонимам.
     *
     * <p>Зелёный и до, и после правки. Роняет его неправильная реализация — положить
     * {@code /ws-status/**} в {@code permitAll()} вместо списка исключений CSRF.
     */
    @Test
    void sockJsEndpointStillRequiresAuthentication() throws Exception {
        mockMvc.perform(get("/ws-status/info"))
                .andExpect(status().isUnauthorized());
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
