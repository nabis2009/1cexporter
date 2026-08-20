package com.onec.log.server.config;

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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Verifies that the UI's own path to the Actuator endpoints still works: a browser session, and
 * nothing else.
 *
 * <p>This is the one thing {@code ActuatorSecurityTest} cannot check. {@code springSecurity()}
 * installs {@code TestSecurityContextRepository}, so {@code @WithMockUser} authenticates
 * regardless of the chain's session policy — the suite would stay green with
 * {@code SessionCreationPolicy.STATELESS}, under which the Health page and the dashboard version
 * silently break, because {@code STATELESS} stops the context from being read out of the session
 * at all. Hence a real container, a real form login and a real {@code JSESSIONID}.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "management.endpoints.web.exposure.include=health,info,prometheus,metrics",
                "management.endpoint.health.show-details=when_authorized",
                "management.info.java.enabled=true",
                "management.info.os.enabled=false"
        })
class ActuatorSessionAuthIntegrationTest {

    private static final Pattern CSRF_TOKEN = Pattern.compile(
            "name=\"_csrf\"\\s+value=\"([^\"]+)\"");

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void usersFile(DynamicPropertyRegistry registry) throws IOException {
        Path directory = Files.createTempDirectory("actuator-session-it");
        directory.toFile().deleteOnExit();
        registry.add("onec.log.security.users-file", () -> directory.resolve("users.json").toString());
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
    void sessionAuthenticatedBrowserCanReadInfoAndMetrics() throws Exception {
        try (HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()) {

            String session = login(client);

            assertThat(get(client, "/actuator/info", session).statusCode())
                    .as("the dashboard reads /actuator/info with nothing but the session cookie")
                    .isEqualTo(200);
            assertThat(get(client, "/actuator/metrics/jvm.memory.used", session).statusCode())
                    .as("the Health page reads metrics the same way")
                    .isEqualTo(200);

            HttpResponse<String> health = get(client, "/actuator/health", session);
            assertThat(health.body())
                    .as("show-details=when_authorized must see the session as authenticated")
                    .contains("components");
        }
    }

    @Test
    void anonymousBrowserIsRefusedWithoutABasicChallenge() throws Exception {
        try (HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()) {

            HttpResponse<String> response = get(client, "/actuator/info", null);

            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(response.headers().firstValue("WWW-Authenticate"))
                    .as("a challenge would pop the browser's native login dialog over the UI")
                    .isEmpty();
            assertThat(sessionCookie(response))
                    .as("an anonymous scrape must not mint a session: the default request cache "
                            + "would create one while saving the request before the entry point")
                    .isNull();
        }
    }

    /**
     * Three steps, not one: CSRF is only disabled for {@code /api/**}, so the login form's token
     * has to be fetched first. A Basic request would not help — {@code BasicAuthenticationFilter}
     * keeps its default request-scoped context repository and creates no session.
     */
    private String login(HttpClient client) throws IOException, InterruptedException {
        HttpResponse<String> loginPage = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl() + "/login")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        String session = sessionCookie(loginPage);
        Matcher matcher = CSRF_TOKEN.matcher(loginPage.body());
        assertThat(matcher.find()).as("login form must carry a CSRF token").isTrue();

        String form = "username=admin&password=admin&_csrf="
                + URLEncoder.encode(matcher.group(1), StandardCharsets.UTF_8);

        HttpResponse<String> submitted = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl() + "/login"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .header("Cookie", session)
                        .POST(HttpRequest.BodyPublishers.ofString(form))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(submitted.statusCode()).as("form login must redirect on success").isEqualTo(302);
        assertThat(submitted.headers().firstValue("Location").orElse(""))
                .as("a redirect back to /login?error means the credentials were rejected")
                .doesNotContain("error");

        String renewed = sessionCookie(submitted);
        return renewed != null ? renewed : session;
    }

    private HttpResponse<String> get(HttpClient client, String path, String sessionCookie)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .timeout(Duration.ofSeconds(5))
                .GET();
        if (sessionCookie != null) {
            request.header("Cookie", sessionCookie);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String sessionCookie(HttpResponse<String> response) {
        List<String> cookies = response.headers().allValues("set-cookie");
        return cookies.stream()
                .filter(cookie -> cookie.startsWith("JSESSIONID="))
                .map(cookie -> cookie.substring(0, cookie.indexOf(';') > 0
                        ? cookie.indexOf(';')
                        : cookie.length()))
                .findFirst()
                .orElse(null);
    }

    private String baseUrl() {
        return "http://localhost:" + port;
    }
}
