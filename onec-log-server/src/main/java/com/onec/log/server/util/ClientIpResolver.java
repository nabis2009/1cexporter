package com.onec.log.server.util;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Resolves the client IP address from an HTTP request.
 *
 * <p>When {@code trustForwardedHeaders} is enabled, checks {@code X-Forwarded-For}
 * and {@code X-Real-IP} headers before falling back to {@link HttpServletRequest#getRemoteAddr()}.
 *
 * <p><strong>Security note:</strong> {@code X-Forwarded-For} and {@code X-Real-IP}
 * headers can be spoofed by clients. These headers should only be trusted when the
 * application is deployed behind a reverse proxy (e.g., Nginx, HAProxy) that
 * overwrites or sanitizes them.
 */
public final class ClientIpResolver {

    private static final String HEADER_X_FORWARDED_FOR = "X-Forwarded-For";
    private static final String HEADER_X_REAL_IP = "X-Real-IP";

    private final boolean trustForwardedHeaders;

    public ClientIpResolver(boolean trustForwardedHeaders) {
        this.trustForwardedHeaders = trustForwardedHeaders;
    }

    /**
     * Extracts the client IP address from the HTTP request.
     *
     * <p>When forwarded headers are trusted, checks headers in order:
     * <ol>
     *     <li>{@code X-Forwarded-For} — first IP from the comma-separated list</li>
     *     <li>{@code X-Real-IP}</li>
     *     <li>{@code HttpServletRequest.getRemoteAddr()} as fallback</li>
     * </ol>
     *
     * @param request the HTTP request, may be {@code null}
     * @return the resolved client IP address, or {@code "unknown"} if request is null
     */
    public String resolve(HttpServletRequest request) {
        if (request == null) {
            return "unknown";
        }
        if (trustForwardedHeaders) {
            String xForwardedFor = request.getHeader(HEADER_X_FORWARDED_FOR);
            if (xForwardedFor != null && !xForwardedFor.isBlank()) {
                return xForwardedFor.split(",")[0].trim();
            }
            String xRealIp = request.getHeader(HEADER_X_REAL_IP);
            if (xRealIp != null && !xRealIp.isBlank()) {
                return xRealIp.trim();
            }
        }
        return request.getRemoteAddr();
    }
}
