package com.onec.log.server.filter;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class OriginValidationFilterTest {

    private OriginValidationFilter filter;

    @Mock
    private FilterChain filterChain;

    private MockHttpServletRequest request;
    private MockHttpServletResponse response;

    @BeforeEach
    void setUp() {
        filter = new OriginValidationFilter(new JsonMapper());
        request = new MockHttpServletRequest();
        response = new MockHttpServletResponse();
        request.addHeader("Host", "localhost:8080");
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "OPTIONS", "HEAD"})
    void shouldPassSafeMethodsWithoutOrigin(String method) throws Exception {
        request.setMethod(method);
        request.setServletPath("/api/status");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldPassPostWithValidOrigin() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "http://localhost:8080");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldRejectPostWithInvalidOrigin() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "http://evil.com");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verifyNoInteractions(filterChain);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
        assertThat(response.getContentAsString()).contains("Origin validation failed");
    }

    @Test
    void shouldPassPostWithValidRefererWhenOriginAbsent() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/config/save");
        request.addHeader("Referer", "http://localhost:8080/config");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldPassPostWithoutOriginAndReferer() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldRejectPostWithFormUrlEncodedContentType() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "http://localhost:8080");
        request.setContentType("application/x-www-form-urlencoded");
        request.setContent("name=test".getBytes(StandardCharsets.UTF_8));

        filter.doFilter(request, response, filterChain);

        verifyNoInteractions(filterChain);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
        assertThat(response.getContentAsString()).contains("Invalid Content-Type");
    }

    @Test
    void shouldPassPostWithJsonContentTypeAndCharset() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "http://localhost:8080");
        request.setContentType("application/json;charset=UTF-8");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @ParameterizedTest
    @CsvSource({
            "DELETE, /api/storages/1",
            "PATCH,  /api/user",
            "POST,   /api/storages/test-id/test"
    })
    void shouldPassWithValidOriginAndNoBody(String method, String path) throws Exception {
        request.setMethod(method);
        request.setServletPath(path);
        request.addHeader("Origin", "http://localhost:8080");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldRejectDeleteWithInvalidOrigin() throws Exception {
        request.setMethod("DELETE");
        request.setServletPath("/api/storages/1");
        request.addHeader("Origin", "http://attacker.com");

        filter.doFilter(request, response, filterChain);

        verifyNoInteractions(filterChain);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
    }

    @Test
    void shouldPassDeleteWithoutOriginAndReferer() throws Exception {
        request.setMethod("DELETE");
        request.setServletPath("/api/storages/1");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldPassNonApiPostRequest() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/login");
        request.setContentType("application/x-www-form-urlencoded");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldHandleOriginWithDifferentPort() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "http://localhost:3000");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldRejectPutWithFormContentType() throws Exception {
        request.setMethod("PUT");
        request.setServletPath("/api/config/update");
        request.addHeader("Origin", "http://localhost:8080");
        request.setContentType("multipart/form-data");
        request.setContent("data".getBytes(StandardCharsets.UTF_8));

        filter.doFilter(request, response, filterChain);

        verifyNoInteractions(filterChain);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
        assertThat(response.getContentAsString()).contains("Invalid Content-Type");
    }

    @Test
    void shouldRejectPatchWithBodyButWithoutContentType() throws Exception {
        request.setMethod("PATCH");
        request.setServletPath("/api/user");
        request.addHeader("Origin", "http://localhost:8080");
        request.setContent("{\"name\":\"test\"}".getBytes(StandardCharsets.UTF_8));

        filter.doFilter(request, response, filterChain);

        verifyNoInteractions(filterChain);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
        assertThat(response.getContentAsString()).contains("Invalid Content-Type");
    }

    @Test
    void shouldHandleMalformedOriginUrl() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "not-a-valid-url://[broken");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verifyNoInteractions(filterChain);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
    }

    @Test
    void shouldReturnJsonErrorResponse() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "http://evil.com");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        assertThat(response.getContentType()).isEqualTo("application/json");
        assertThat(response.getContentAsString()).contains("\"error\":\"Forbidden\"");
    }

    @Test
    void shouldMatchHostCaseInsensitively() throws Exception {
        request = new MockHttpServletRequest();
        request.addHeader("Host", "MyServer.Local:8080");
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "http://myserver.local:8080");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldUseServerNameWhenHostHeaderAbsent() throws Exception {
        request = new MockHttpServletRequest();
        request.setServerName("localhost");
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "http://localhost:8080");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldPassPatchWithValidOriginAndJsonContentType() throws Exception {
        request.setMethod("PATCH");
        request.setServletPath("/api/user");
        request.addHeader("Origin", "http://localhost:8080");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldPassPostWithBlankOriginAndNoReferer() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "   ");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldPassPostWithBlankOriginAndValidReferer() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "   ");
        request.addHeader("Referer", "http://localhost:8080/storages");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    void shouldPassWithIpv6HostAndMatchingOrigin() throws Exception {
        request = new MockHttpServletRequest();
        request.addHeader("Host", "[::1]:8080");
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "http://[::1]:8080");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    /**
     * Отклонённый запрос логирует четыре подконтрольных клиенту значения. Перенос строки внутри
     * {@code Origin} давал бы вторую строку в логе — готовую фальшивую запись.
     */
    @Test
    void shouldSanitizeHeadersInRejectionLog() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.addHeader("Origin", "http://evil.example.com\r\nRequest rejected: reason=none");
        request.setContentType("application/json");

        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(OriginValidationFilter.class);
        var listAppender = new ListAppender<ILoggingEvent>();
        listAppender.start();
        logger.addAppender(listAppender);

        try {
            filter.doFilter(request, response, filterChain);

            assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
            assertThat(listAppender.list).isNotEmpty();
            String message = listAppender.list.getLast().getFormattedMessage();
            assertThat(message).doesNotContain("\r").doesNotContain("\n");
            assertThat(message).contains("evil.example.com__Request rejected");
        } finally {
            logger.detachAppender(listAppender);
        }
    }

    // === fail-open в shouldNotFilter ===

    /**
     * {@code getServletPath()} при некоторых маппингах и типах диспатча возвращает пустую строку,
     * и тогда условие {@code !"".startsWith("/api/")} истинно — фильтр молча выключался целиком.
     * Путь считается из {@code requestURI}, который спецификацией задан непустым.
     */
    @Test
    void shouldStillFilterWhenServletPathIsEmpty() throws Exception {
        request.setMethod("POST");
        request.setServletPath("");                 // как при некоторых маппингах сервлета
        request.setRequestURI("/api/storages");
        request.addHeader("Origin", "http://evil.example.com");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain, never()).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
    }

    @Test
    void shouldRespectContextPathWhenResolvingApiPrefix() throws Exception {
        request.setMethod("POST");
        request.setServletPath("");
        request.setContextPath("/exporter");
        request.setRequestURI("/exporter/api/storages");
        request.addHeader("Origin", "http://evil.example.com");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
    }

    // === отсутствие Origin и Referer ===

    /**
     * Запрос с валидной сессионной кукой и без Origin/Referer — это и есть условие CSRF.
     * Раньше он проходил наравне с curl.
     */
    @Test
    void shouldRejectSessionAuthenticatedRequestWithoutOriginOrReferer() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.setRequestURI("/api/storages");
        request.setContentType("application/json");
        request.setRequestedSessionId("A1B2C3");
        request.setRequestedSessionIdValid(true);

        filter.doFilter(request, response, filterChain);

        verify(filterChain, never()).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
    }

    /** API-first клиенты (curl, Postman, сервер-сервер) сессионной куки не шлют и проходят. */
    @Test
    void shouldAllowNonSessionRequestWithoutOriginOrReferer() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.setRequestURI("/api/storages");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    /** Протухшая кука сессией не является — блокировать такой запрос незачем. */
    @Test
    void shouldAllowRequestWithInvalidSessionIdAndNoOrigin() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.setRequestURI("/api/storages");
        request.setContentType("application/json");
        request.setRequestedSessionId("STALE");
        request.setRequestedSessionIdValid(false);

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    /** Сессионный запрос с корректным Origin проходит — UI не должен сломаться. */
    @Test
    void shouldAllowSessionAuthenticatedRequestWithMatchingOrigin() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.setRequestURI("/api/storages");
        request.addHeader("Origin", "http://localhost:8080");
        request.setContentType("application/json");
        request.setRequestedSessionId("A1B2C3");
        request.setRequestedSessionIdValid(true);

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    /**
     * {@code getRequestURI()} спецификацией определён как НЕдекодированный, а маршрутизация идёт
     * по декодированному пути: {@code POST /%61pi/storages} доходит до контроллера
     * {@code /api/storages}. Пока путь брался только из сырого URI, такой запрос не опознавался
     * как API-шный, и фильтр снимал разом и проверку Origin, и требование application/json.
     * Воспроизводилось на собранном сервере: хранилище создавалось в обход фильтра.
     */
    @Test
    void shouldFilterPercentEncodedApiPath() throws Exception {
        request.setMethod("POST");
        request.setServletPath("");
        request.setRequestURI("/%61pi/storages");   // "/api/storages" после декодирования
        request.addHeader("Origin", "http://evil.example.com");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain, never()).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
    }

    /** Тот же обход применительно к CSRF-ветке: сессионная кука и закодированный путь. */
    @Test
    void shouldRejectSessionRequestOnPercentEncodedApiPath() throws Exception {
        request.setMethod("POST");
        request.setServletPath("");
        request.setRequestURI("/%61pi/storages");
        request.setContentType("application/json");
        request.setRequestedSessionId("A1B2C3");
        request.setRequestedSessionIdValid(true);

        filter.doFilter(request, response, filterChain);

        verify(filterChain, never()).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
    }

    /**
     * Второй источник пути изолирован: {@code servletPath} указывает на API, а {@code requestURI}
     * — мимо. Если оба задать одинаково, тест пройдёт и при полностью удалённом fallback'е, то
     * есть не проверит ничего.
     */
    @Test
    void shouldFilterWhenOnlyServletPathIdentifiesApi() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/api/storages");
        request.setRequestURI("/x");
        request.addHeader("Origin", "http://evil.example.com");
        request.setContentType("application/json");

        filter.doFilter(request, response, filterChain);

        verify(filterChain, never()).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
    }

    /** Не-API пути фильтр по-прежнему не трогает — иначе он начнёт мешать статике и UI. */
    @Test
    void shouldNotFilterNonApiPaths() throws Exception {
        request.setMethod("POST");
        request.setServletPath("/login");
        request.setRequestURI("/login");
        request.addHeader("Origin", "http://evil.example.com");
        request.setContentType("application/x-www-form-urlencoded");

        filter.doFilter(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }
}
