package com.onec.log.server.config;

import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.http.HttpStatus;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Authorization rules for the Actuator endpoints.
 *
 * <p>The management properties are repeated here deliberately, and with exactly the shipped
 * values: {@code src/test/resources/application.properties} shadows the module's main file (Boot
 * resolves a single {@code classpath:/application.properties}, and test classes come first), so
 * without them only {@code health} would be exposed and the test would be asserting against a
 * configuration that does not exist in production.
 *
 * <p>What this class cannot cover is authentication through a real session — {@code springSecurity()}
 * installs a test context repository, so {@code @WithMockUser} would pass under any session policy.
 * That gap is covered by {@code ActuatorSessionAuthIntegrationTest}.
 */
@SpringBootTest(properties = {
        "management.endpoints.web.exposure.include=health,info,prometheus,metrics",
        "management.endpoint.health.show-details=when_authorized",
        "management.info.java.enabled=true",
        "management.info.os.enabled=false"
})
class ActuatorSecurityTest {

    @Autowired
    private WebApplicationContext context;

    private MockMvc mockMvc;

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

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders
                .webAppContextSetup(context)
                .apply(springSecurity())
                .build();
    }

    /**
     * Проверяется доступ, а не состояние: в тестовом контексте бэкенды недоступны, поэтому
     * здоровье вполне законно отвечает 503. Значение имеет только то, что запрос без учётных
     * данных не отклонён авторизацией — иначе пробы Docker и Kubernetes считали бы приложение
     * мёртвым.
     */
    @Test
    void healthIsOpenForProbes() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(result -> assertThat(result.getResponse().getStatus())
                        .isNotIn(HttpStatus.UNAUTHORIZED.value(), HttpStatus.FORBIDDEN.value()));
    }

    /**
     * Пробы Kubernetes смотрят на подпути; {@code EndpointRequest.to("health")} покрывает их,
     * добавляя {@code /**} к пути эндпоинта.
     */
    @Test
    void healthSubPathsAreOpenForProbes() throws Exception {
        mockMvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    }

    @Test
    void prometheusRequiresAdmin() throws Exception {
        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(roles = "USER")
    void prometheusIsForbiddenForPlainUser() throws Exception {
        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void prometheusIsAllowedForAdmin() throws Exception {
        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isOk());
    }

    @Test
    void infoRequiresAuthentication() throws Exception {
        mockMvc.perform(get("/actuator/info")).andExpect(status().isUnauthorized());
    }

    @Test
    void metricsRequireAuthentication() throws Exception {
        mockMvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());
    }

    /**
     * UI читает {@code info} и {@code metrics} под обычным пользователем — обе страницы должны
     * остаться рабочими, поэтому здесь именно {@code authenticated}, а не {@code hasRole(ADMIN)}.
     */
    @Test
    @WithMockUser(roles = "USER")
    void infoAndMetricsAreReadableByAuthenticatedUser() throws Exception {
        mockMvc.perform(get("/actuator/info")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/metrics/jvm.memory.used")).andExpect(status().isOk());
    }

    @Test
    void linksEndpointRequiresAuthentication() throws Exception {
        mockMvc.perform(get("/actuator")).andExpect(status().isUnauthorized());
    }

    /**
     * Закрепляет {@code HttpStatusEntryPoint}: с челленджем браузер поднял бы нативный диалог
     * логина поверх UI, как только истечёт сессия.
     */
    @Test
    void anonymousRejectionCarriesNoBasicChallenge() throws Exception {
        mockMvc.perform(get("/actuator/info"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist("WWW-Authenticate"));
    }
}
