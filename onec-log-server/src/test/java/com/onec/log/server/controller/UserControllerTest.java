package com.onec.log.server.controller;

import tools.jackson.databind.json.JsonMapper;
import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.config.SecurityProperties;
import com.onec.log.server.security.LoginAttemptService;
import com.onec.log.server.security.UserCredentials;
import com.onec.log.server.security.UserCredentialsStore;
import com.onec.log.server.security.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class UserControllerTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private UserCredentialsStore credentialsStore;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private LoginAttemptService loginAttemptService;

    @Autowired
    private SecurityProperties securityProperties;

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

        @Bean
        public JsonMapper fasterxmlObjectMapper() {
            return new JsonMapper();
        }
    }

    /**
     * Свой users-file на класс — потому что этот тест в него пишет.
     *
     * <p>{@code credentialsStore.saveAll(…)} в {@link #setUp()} перезаписывает файл целиком. Без
     * изоляции жертвой стал бы общий {@code target/test-users.json}, из которого исчез бы
     * бутстрапный admin/admin; инвариант общего файла и цена его нарушения описаны в
     * {@code src/test/resources/application.properties}.
     */
    @DynamicPropertySource
    static void isolatedUsersFile(DynamicPropertyRegistry registry) throws IOException {
        Path directory = Files.createTempDirectory("user-controller-test");
        directory.toFile().deleteOnExit();
        registry.add("onec.log.security.users-file", () -> directory.resolve("users.json").toString());
    }

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders
                .webAppContextSetup(context)
                .apply(springSecurity())
                .build();

        credentialsStore.saveAll(List.of(
                new UserCredentials("testuser", passwordEncoder.encode("password"), UserRole.USER, true),
                new UserCredentials("existing", passwordEncoder.encode("pass123"), UserRole.USER, true)
        ));
    }

    @Test
    @WithMockUser(username = "testuser", roles = "USER")
    void updateUser_changeUsername_returnsOk() throws Exception {
        mockMvc.perform(put("/api/user")
                        .header("Origin", "http://localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"newname","currentPassword":"password"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Данные обновлены. Выполните повторный вход."));
    }

    @Test
    @WithMockUser(username = "testuser", roles = "USER")
    void updateUser_duplicateUsername_returnsBadRequest() throws Exception {
        mockMvc.perform(put("/api/user")
                        .header("Origin", "http://localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"existing","currentPassword":"password"}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Пользователь с таким именем уже существует"));
    }

    @Test
    @WithMockUser(username = "testuser", roles = "USER")
    void updateUser_wrongCurrentPassword_returnsBadRequest() throws Exception {
        mockMvc.perform(put("/api/user")
                        .header("Origin", "http://localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"newname","currentPassword":"wrongpass"}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Неверный текущий пароль"));
    }

    /**
     * Смена собственного пароля идёт мимо {@code AuthenticationManager}, поэтому события
     * аутентификации на неверный `currentPassword` не публикуются. Без явного учёта этот путь
     * остался бы неограниченным оракулом перебора для любого, кто держит сессию.
     */
    @Test
    @WithMockUser(username = "testuser", roles = "USER")
    void updateUser_repeatedWrongCurrentPassword_locksAccount() throws Exception {
        int maxAttempts = securityProperties.getLockout().getMaxAttempts();

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            mockMvc.perform(put("/api/user")
                            .header("Origin", "http://localhost")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"username":"newname","currentPassword":"wrongpass"}"""))
                    .andExpect(status().isBadRequest());
        }

        assertThat(loginAttemptService.isLocked("testuser")).isTrue();
    }

    @Test
    @WithMockUser(username = "testuser", roles = "USER")
    void updateUser_noChanges_returnsOk() throws Exception {
        mockMvc.perform(put("/api/user")
                        .header("Origin", "http://localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"currentPassword":"password"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Данные не изменены."));
    }
}
