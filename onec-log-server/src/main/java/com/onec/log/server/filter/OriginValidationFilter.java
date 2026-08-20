package com.onec.log.server.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.onec.log.server.util.LogSanitizer.URL_MAX_LENGTH;
import static com.onec.log.server.util.LogSanitizer.sanitize;

/**
 * Validates Origin and Referer headers for mutating HTTP requests to /api/** endpoints.
 *
 * <p>This filter serves as a compensating control for disabled CSRF protection on REST API endpoints.
 * For mutating methods (POST, PUT, DELETE, PATCH), it verifies that the request originates
 * from the same host by checking Origin or Referer headers. Additionally, for methods that carry
 * a request body (POST, PUT, PATCH), it enforces {@code application/json} Content-Type to prevent
 * cross-site form submissions.
 *
 * <p>Safe methods (GET, HEAD, OPTIONS) pass through without validation.
 *
 * @see <a href="https://cheatsheetseries.owasp.org/cheatsheets/Cross-Site_Request_Forgery_Prevention_Cheat_Sheet.html">
 *     OWASP CSRF Prevention Cheat Sheet</a>
 */
@Component
public class OriginValidationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(OriginValidationFilter.class);

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private static final Set<String> METHODS_WITH_BODY = Set.of("POST", "PUT", "PATCH");
    @SuppressWarnings("java:S1075") // фиксированный prefix API, не подлежит конфигурации
    private static final String API_PATH_PREFIX = "/api/";
    private static final String CONTENT_TYPE_JSON = "application/json";

    private final JsonMapper objectMapper;

    public OriginValidationFilter(JsonMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !isApiRequest(request)
                || SAFE_METHODS.contains(request.getMethod().toUpperCase(Locale.ROOT));
    }

    /**
     * Относится ли запрос к {@code /api/**}. Решение принимается fail-closed по <b>двум</b>
     * независимым источникам пути: достаточно, чтобы хотя бы один из них указывал на API.
     *
     * <p>Один источник здесь недостаточен, и каждый по отдельности уже давал дыру.
     *
     * <p>{@link HttpServletRequest#getServletPath()} зависит от маппинга сервлета и типа диспатча
     * и при некоторых конфигурациях возвращает пустую строку — тогда {@code !"".startsWith("/api/")}
     * истинно, и фильтр выключается целиком.
     *
     * <p>{@link HttpServletRequest#getRequestURI()} спецификацией определён как <b>недекодированный</b>,
     * а маршрутизация идёт по декодированному пути. {@code POST /%61pi/storages} доходит до
     * контроллера {@code /api/storages}, но по сырому URI не опознаётся как API-запрос — то есть
     * снимаются разом и проверка Origin/Referer, и требование {@code application/json}. Это не
     * гипотетическая конфигурация, а вектор, который атакующий задаёт сам.
     *
     * <p>{@link UrlPathHelper#getPathWithinApplication} декодирует путь и снимает
     * {@code contextPath}, то есть даёт ровно тот путь, по которому запрос будет смаршрутизирован.
     * Он основной; сырой {@code servletPath} оставлен вторым мнением, чтобы отказ хелпера
     * (например, на нестандартном URI) не превращался в пропуск.
     */
    private static boolean isApiRequest(HttpServletRequest request) {
        String servletPath = request.getServletPath();
        if (servletPath != null && servletPath.startsWith(API_PATH_PREFIX)) {
            return true;
        }
        return decodedPath(request).startsWith(API_PATH_PREFIX);
    }

    private static String decodedPath(HttpServletRequest request) {
        try {
            return UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        } catch (RuntimeException _) {
            // Путь не разобран — считаем запрос API-шным и фильтруем: пропускать безопаснее нельзя.
            return API_PATH_PREFIX;
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String method = request.getMethod().toUpperCase(Locale.ROOT);

        if (!isOriginValid(request)) {
            rejectRequest(response, request, "Origin validation failed");
            return;
        }

        if (METHODS_WITH_BODY.contains(method) && hasRequestBody(request) && !isContentTypeJson(request)) {
            rejectRequest(response, request, "Invalid Content-Type for mutating request");
            return;
        }

        filterChain.doFilter(request, response);
    }

    /**
     * Сверяет Origin/Referer с хостом запроса.
     *
     * <p>Когда обоих заголовков нет, решение зависит от способа аутентификации. Раньше такой
     * запрос пропускался всегда — ради API-first клиентов (curl, Postman, сервер-сервер), которые
     * Origin не шлют. Но ровно в этой ветке проходил и браузерный CSRF: запрос, приложивший
     * сессионную куку, ничем не отличался от curl.
     *
     * <p>Теперь блокируется только то, что действительно является условием CSRF, — запрос с
     * валидной сессионной кукой. HTTP Basic без куки пропускается как прежде.
     *
     * <p>Масштаб выигрыша стоит назвать честно: основной вектор уже закрыт двумя другими мерами —
     * {@code server.servlet.session.cookie.same-site=lax} не даёт браузеру приложить куку к
     * кросс-сайтовому POST, а требование {@code application/json} отсекает простые формы.
     * Остаётся атака с того же site (например, с поддомена) и браузеры, не поддерживающие
     * SameSite. Это дополнительный слой, а не единственный барьер.
     */
    private boolean isOriginValid(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin != null && !origin.isBlank()) {
            return sourceMatches(origin, request);
        }

        String referer = request.getHeader("Referer");
        if (referer != null && !referer.isBlank()) {
            return sourceMatches(referer, request);
        }

        return !isSessionAuthenticated(request);
    }

    /**
     * Пришёл ли запрос с валидной сессионной кукой.
     *
     * <p>Через контейнерный API, а не через {@code getCookies()} с литералом {@code JSESSIONID}:
     * имя куки настраивается ({@code server.servlet.session.cookie.name}), и захардкоженное имя
     * разошлось бы с конфигурацией молча.
     */
    private static boolean isSessionAuthenticated(HttpServletRequest request) {
        return request.getRequestedSessionId() != null && request.isRequestedSessionIdValid();
    }

    /**
     * Сверяет источник с хостом запроса.
     *
     * <p><b>Почему только хост, без схемы и порта.</b> Сравнивать полный origin выглядит строже и
     * закрыло бы случай «другой сервис на той же машине» ({@code http://localhost:3000} для
     * запроса на {@code localhost:8080}). Но у приложения нет обработки forwarded-заголовков:
     * {@code server.forward-headers-strategy} не задан, а {@code trust-forwarded-headers} по
     * умолчанию выключен. За документированным в SECURITY.md nginx
     * ({@code proxy_set_header Host $host}, TLS терминируется прокси) браузер шлёт
     * {@code Origin: https://host}, а до приложения запрос доходит как {@code http} с
     * {@code Host} без порта. Сравнение схемы дало бы https против http, сравнение порта — 443
     * против 80, и КАЖДЫЙ мутирующий запрос из браузера получал бы 403.
     *
     * <p>То есть ужесточение здесь безопасно только вместе с поддержкой
     * {@code X-Forwarded-Proto}/{@code X-Forwarded-Port}, а это отдельное поведенческое изменение:
     * доверие к forwarded-заголовкам в этом проекте намеренно выключено по умолчанию и
     * настраивается через {@code onec.log.server.trust-forwarded-headers}. Вынесено из этой правки.
     */
    private boolean sourceMatches(String sourceUrl, HttpServletRequest request) {
        try {
            URI uri = URI.create(sourceUrl);
            String sourceHost = uri.getHost();
            String requestHost = extractHost(request);
            return sourceHost != null && sourceHost.equalsIgnoreCase(requestHost);
        } catch (IllegalArgumentException _) {
            log.warn("Malformed URL in Origin/Referer header: url={}, remoteAddr={}",
                    sanitize(sourceUrl, URL_MAX_LENGTH), sanitize(request.getRemoteAddr()));
            return false;
        }
    }

    private String extractHost(HttpServletRequest request) {
        String hostHeader = request.getHeader("Host");
        if (hostHeader != null && !hostHeader.isBlank()) {
            if (hostHeader.startsWith("[")) {
                int bracketEnd = hostHeader.indexOf(']');
                return bracketEnd > 0 ? hostHeader.substring(0, bracketEnd + 1) : hostHeader;
            }
            int portSeparator = hostHeader.indexOf(':');
            return portSeparator > 0 ? hostHeader.substring(0, portSeparator) : hostHeader;
        }
        return request.getServerName();
    }

    private boolean hasRequestBody(HttpServletRequest request) {
        return request.getContentLengthLong() > 0
                || request.getHeader("Transfer-Encoding") != null;
    }

    private boolean isContentTypeJson(HttpServletRequest request) {
        String contentType = request.getContentType();
        return contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith(CONTENT_TYPE_JSON);
    }

    /**
     * Отказ пишется в лог до отправки 403.
     *
     * <p>Путь берётся тот же, по которому принималось решение ({@link #decodedPath}), а не
     * {@code getServletPath()}. Именно в сценарии, ради которого фильтр правился —
     * {@code POST /%61pi/storages} — {@code servletPath} пуст, и запись выглядела как
     * {@code uri=} без пути: заблокированная попытка обхода не говорила, какой адрес атаковали,
     * а при разборе инцидента нужно ровно это.
     */
    private void rejectRequest(HttpServletResponse response, HttpServletRequest request,
                               String reason) throws IOException {
        if (log.isWarnEnabled()) {
            log.warn("Request rejected: reason={}, method={}, uri={}, origin={}, referer={}, remoteAddr={}",
                    sanitize(reason), sanitize(request.getMethod()), sanitize(decodedPath(request)),
                    sanitize(request.getHeader("Origin"), URL_MAX_LENGTH),
                    sanitize(request.getHeader("Referer"), URL_MAX_LENGTH),
                    sanitize(request.getRemoteAddr()));
        }

        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(CONTENT_TYPE_JSON);
        objectMapper.writeValue(response.getWriter(), Map.of("error", "Forbidden", "message", reason));
    }
}
