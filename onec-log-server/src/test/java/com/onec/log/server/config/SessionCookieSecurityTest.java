package com.onec.log.server.config;

import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Pins the session cookie attributes that protect the UI session.
 *
 * <p>Runs against a real servlet container on a random port: the {@code SameSite} attribute is
 * applied by Tomcat's cookie processor, which rewrites the {@code Set-Cookie} header — it never
 * reaches {@code SessionCookieConfig}, so reading that config object would assert nothing.
 *
 * <p>The properties are declared here on purpose. {@code src/test/resources/application.properties}
 * shadows the module's main {@code application.properties} (Boot resolves a single
 * {@code classpath:/application.properties} and test classes come first on the classpath), so
 * without them this test would verify Boot's defaults instead of the shipped configuration.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "server.servlet.session.cookie.secure=true",
                "server.servlet.session.cookie.same-site=lax",
                "server.servlet.session.cookie.http-only=true"
        })
class SessionCookieSecurityTest {

    @LocalServerPort
    private int port;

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

    /**
     * Guards the shipped default itself. The test above declares its own properties — it has to,
     * because the test-classpath {@code application.properties} shadows the main one — so it stays
     * green even if the shipped file is reverted to {@code secure=false}. Reading the file directly
     * is the only way to pin what users actually get. Surefire runs with the module directory as
     * the working directory.
     */
    @Test
    void shippedConfigurationEnablesSecureCookie() throws IOException {
        String shipped = Files.readString(Path.of("src/main/resources/application.properties"));

        assertThat(shipped)
                .as("secure=true must be the shipped default")
                .contains("server.servlet.session.cookie.secure=true");
    }

    @Test
    void sessionCookieIsSecureHttpOnlyAndSameSiteLax() throws Exception {
        String sessionCookie = requestSessionCookie();

        assertThat(sessionCookie).contains("Secure");
        assertThat(sessionCookie).contains("HttpOnly");
        assertThat(sessionCookie).containsIgnoringCase("SameSite=Lax");
    }

    /**
     * Fetches the login page and returns its {@code JSESSIONID} cookie. Rendering the form
     * materializes the CSRF token (CSRF is only disabled for {@code /api/**}), which is what
     * creates the session in the first place.
     */
    private String requestSessionCookie() throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build()) {

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + "/login"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);

            List<String> cookies = response.headers().allValues("set-cookie");
            return cookies.stream()
                    .filter(cookie -> cookie.startsWith("JSESSIONID="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError(
                            "GET /login must set a JSESSIONID cookie, got: " + cookies));
        }
    }
}
