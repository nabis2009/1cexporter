package com.onec.log.server.security;

import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * End-to-end proof that the lockout is actually reachable.
 *
 * <p>Everything else about the mechanism can be unit-tested, but one link cannot: whether
 * {@code DefaultAuthenticationEventPublisher} really publishes failure events once the application
 * supplies its own {@code SecurityFilterChain} and {@code UserDetailsService}. If it does not, every
 * unit test still passes and the feature is silently absent — so the assertion that matters is the
 * one made against a running container: after enough wrong passwords, the <em>correct</em> password
 * is refused too.
 *
 * <p>The users file points at a temp directory, where {@code UserCredentialsStore} seeds the
 * default admin/admin on first start.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "onec.log.security.lockout.enabled=true",
                "onec.log.security.lockout.max-attempts=3",
                "onec.log.security.lockout.window=15m",
                "onec.log.security.lockout.lockout-duration=15m"
        })
class LoginLockoutIntegrationTest {

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void usersFile(DynamicPropertyRegistry registry) throws IOException {
        Path directory = Files.createTempDirectory("lockout-it");
        directory.toFile().deleteOnExit();
        registry.add("onec.log.security.users-file",
                () -> directory.resolve("users.json").toString());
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
    void correctPasswordIsRefusedWhileTheAccountIsLocked() throws Exception {
        try (HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build()) {

            assertThat(statusOf(client, "admin", "admin"))
                    .as("baseline: the seeded account authenticates")
                    .isEqualTo(200);

            for (int attempt = 0; attempt < 3; attempt++) {
                assertThat(statusOf(client, "admin", "wrong-password")).isEqualTo(401);
            }

            assertThat(statusOf(client, "admin", "admin"))
                    .as("the account is locked, so even the right password must be refused")
                    .isEqualTo(401);
        }
    }

    private int statusOf(HttpClient client, String user, String password)
            throws IOException, InterruptedException {
        String credentials = Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/user"))
                .header("Authorization", "Basic " + credentials)
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();

        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
