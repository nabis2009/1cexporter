package com.onec.log.server.audit;

import com.onec.log.server.util.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.slf4j.MarkerFactory;
import org.springframework.stereotype.Component;

import java.security.Principal;
import java.util.Objects;

/**
 * Centralized audit logger for security-sensitive operations.
 *
 * <p>All audit entries are logged at INFO level with the {@code AUDIT} marker,
 * allowing log routing to a separate audit trail via Logback/Log4j configuration.
 *
 * <p>Each entry includes: principal (who), action (what), target (on what),
 * client IP (from where), and result (outcome).
 */
@Component
public class AuditLogger {

    private static final Logger log = LoggerFactory.getLogger("AUDIT");
    private static final Marker AUDIT_MARKER = MarkerFactory.getMarker("AUDIT");

    private final ClientIpResolver clientIpResolver;

    public AuditLogger(ClientIpResolver clientIpResolver) {
        this.clientIpResolver = Objects.requireNonNull(clientIpResolver, "clientIpResolver must not be null");
    }

    /**
     * Logs a successful audit event.
     *
     * @param principal the authenticated user performing the action
     * @param request   the HTTP request for IP extraction
     * @param action    the action performed (e.g., "CREATE_USER", "DELETE_USER")
     * @param target    the target of the action (e.g., username, storage ID)
     */
    public void logSuccess(Principal principal, HttpServletRequest request,
                           String action, String target) {
        Objects.requireNonNull(action, "action must not be null");
        if (log.isInfoEnabled(AUDIT_MARKER)) {
            log.info(AUDIT_MARKER,
                    "action={}, principal={}, target={}, clientIp={}, result=SUCCESS",
                    action, principalName(principal), sanitize(target), clientIpResolver.resolve(request));
        }
    }

    /**
     * Logs a failed audit event.
     *
     * @param principal the authenticated user performing the action
     * @param request   the HTTP request for IP extraction
     * @param action    the action performed
     * @param target    the target of the action
     * @param reason    the reason for failure
     */
    public void logFailure(Principal principal, HttpServletRequest request,
                           String action, String target, String reason) {
        Objects.requireNonNull(action, "action must not be null");
        if (log.isWarnEnabled(AUDIT_MARKER)) {
            log.warn(AUDIT_MARKER,
                    "action={}, principal={}, target={}, clientIp={}, result=FAILURE, reason={}",
                    action, principalName(principal), sanitize(target),
                    clientIpResolver.resolve(request), sanitize(reason));
        }
    }

    private static String principalName(Principal principal) {
        return principal != null ? principal.getName() : "anonymous";
    }

    private static String sanitize(String value) {
        if (value == null) {
            return "null";
        }
        return value.replaceAll("[\\r\\n\\t]", "_");
    }

}
