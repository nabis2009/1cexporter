package com.onec.log.server.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
        return !request.getServletPath().startsWith(API_PATH_PREFIX)
                || SAFE_METHODS.contains(request.getMethod().toUpperCase(Locale.ROOT));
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
     * Validates the Origin/Referer header against the request host.
     * Returns {@code true} when both headers are absent — this is intentional:
     * API-first clients (curl, Postman, server-to-server) do not send Origin/Referer.
     * CSRF protection is ensured by HTTP Basic auth and SameSite cookies.
     */
    private boolean isOriginValid(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin != null && !origin.isBlank()) {
            return hostsMatch(origin, request);
        }

        String referer = request.getHeader("Referer");
        if (referer != null && !referer.isBlank()) {
            return hostsMatch(referer, request);
        }

        return true;
    }

    private boolean hostsMatch(String sourceUrl, HttpServletRequest request) {
        try {
            URI uri = URI.create(sourceUrl);
            String sourceHost = uri.getHost();
            String requestHost = extractHost(request);
            return sourceHost != null && sourceHost.equalsIgnoreCase(requestHost);
        } catch (IllegalArgumentException _) {
            log.warn("Malformed URL in Origin/Referer header: url={}, remoteAddr={}",
                    sourceUrl, request.getRemoteAddr());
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

    private void rejectRequest(HttpServletResponse response, HttpServletRequest request,
                               String reason) throws IOException {
        if (log.isWarnEnabled()) {
            log.warn("Request rejected: reason={}, method={}, uri={}, origin={}, referer={}, remoteAddr={}",
                    reason, request.getMethod(), request.getServletPath(),
                    request.getHeader("Origin"), request.getHeader("Referer"),
                    request.getRemoteAddr());
        }

        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(CONTENT_TYPE_JSON);
        objectMapper.writeValue(response.getWriter(), Map.of("error", "Forbidden", "message", reason));
    }
}
