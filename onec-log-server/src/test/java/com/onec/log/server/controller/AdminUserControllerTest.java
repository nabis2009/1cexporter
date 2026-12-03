package com.onec.log.server.controller;

import tools.jackson.databind.json.JsonMapper;
import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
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

import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class AdminUserControllerTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private UserCredentialsStore credentialsStore;

    @Autowired
    private PasswordEncoder passwordEncoder;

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
        Path directory = Files.createTempDirectory("admin-user-controller-test");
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
                new UserCredentials("admin", passwordEncoder.encode("admin"), UserRole.ADMIN, true),
                new UserCredentials("user1", passwordEncoder.encode("pass1"), UserRole.USER, true)
        ));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void listUsers_asAdmin_returnsOk() throws Exception {
        mockMvc.perform(get("/api/admin/users"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    @WithMockUser(roles = "USER")
    void listUsers_asUser_returnsForbidden() throws Exception {
        mockMvc.perform(get("/api/admin/users"))
                .andExpect(status().isForbidden());
    }

    @Test
    void listUsers_unauthenticated_returnsUnauthorized() throws Exception {
        mockMvc.perform(get("/api/admin/users"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void createUser_asAdmin_returnsCreated() throws Exception {
        mockMvc.perform(post("/api/admin/users")
                        .header("Origin", "http://localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"newadmin","password":"secret","role":"ADMIN"}"""))
                .andExpect(status().isCreated());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void createUser_duplicateUsername_returnsConflict() throws Exception {
        mockMvc.perform(post("/api/admin/users")
                        .header("Origin", "http://localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"admin","password":"secret","role":"ADMIN"}"""))
                .andExpect(status().isConflict());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void updateUser_asAdmin_returnsOk() throws Exception {
        mockMvc.perform(put("/api/admin/users/user1")
                        .header("Origin", "http://localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"role":"ADMIN","enabled":true}"""))
                .andExpect(status().isOk());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void updateUser_notFound_returns404() throws Exception {
        mockMvc.perform(put("/api/admin/users/nonexistent")
                        .header("Origin", "http://localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"role":"USER","enabled":true}"""))
                .andExpect(status().isNotFound());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void deleteUser_asAdmin_returnsOk() throws Exception {
        credentialsStore.saveAll(List.of(
                new UserCredentials("admin", passwordEncoder.encode("admin"), UserRole.ADMIN, true),
                new UserCredentials("admin2", passwordEncoder.encode("admin2"), UserRole.ADMIN, true),
                new UserCredentials("user1", passwordEncoder.encode("pass1"), UserRole.USER, true)
        ));

        mockMvc.perform(delete("/api/admin/users/user1")
                        .header("Origin", "http://localhost"))
                .andExpect(status().isOk());
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void deleteUser_self_returnsBadRequest() throws Exception {
        mockMvc.perform(delete("/api/admin/users/admin")
                        .header("Origin", "http://localhost"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(username = "other", roles = "ADMIN")
    void deleteUser_lastAdmin_returnsBadRequest() throws Exception {
        mockMvc.perform(delete("/api/admin/users/admin")
                        .header("Origin", "http://localhost"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void updateUser_invalidUsername_returnsBadRequest() throws Exception {
        mockMvc.perform(put("/api/admin/users/user@injection")
                        .header("Origin", "http://localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"role":"USER","enabled":true}"""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Имя пользователя может содержать только латинские буквы, цифры, точку, дефис и подчёркивание"));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void deleteUser_invalidUsername_returnsBadRequest() throws Exception {
        mockMvc.perform(delete("/api/admin/users/user@injection")
                        .header("Origin", "http://localhost"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Имя пользователя может содержать только латинские буквы, цифры, точку, дефис и подчёркивание"));
    }
}
