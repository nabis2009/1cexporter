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

import static com.onec.log.server.util.LogSanitizer.sanitize;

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

    /** Principal for events the application raises itself, with no user acting. */
    private static final String SYSTEM_PRINCIPAL = "system";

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
                    sanitize(action), principalName(principal), sanitize(target),
                    sanitize(clientIpResolver.resolve(request)));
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
                    sanitize(action), principalName(principal), sanitize(target),
                    sanitize(clientIpResolver.resolve(request)), sanitize(reason));
        }
    }

    /**
     * Logs a security event raised outside a request-handling thread.
     *
     * <p>Authentication events arrive through {@code ApplicationEvent}s, where there is no
     * {@link HttpServletRequest} to resolve the client IP from. The caller passes what it has —
     * {@code WebAuthenticationDetails.getRemoteAddress()}, which is the <em>immediate peer</em>,
     * not the result of trusted-proxy resolution done by {@link ClientIpResolver} elsewhere. The
     * two can differ behind a reverse proxy; that is accepted rather than papered over, because a
     * forged chain must not be able to influence the record of a lockout.
     *
     * @param action   the security action (e.g. {@code ACCOUNT_LOCKED})
     * @param target   the subject of the action, typically a user name
     * @param clientIp the peer address, may be {@code null}
     * @param reason   why the event was raised
     */
    public void logSecurityEvent(String action, String target, String clientIp, String reason) {
        Objects.requireNonNull(action, "action must not be null");
        if (log.isWarnEnabled(AUDIT_MARKER)) {
            log.warn(AUDIT_MARKER,
                    "action={}, principal={}, target={}, clientIp={}, result=FAILURE, reason={}",
                    sanitize(action), SYSTEM_PRINCIPAL, sanitize(target),
                    sanitize(clientIp), sanitize(reason));
        }
    }

    /**
     * Sanitizes inside the helper, not at the call sites: both log methods route the principal
     * through here, so a future third method cannot forget it.
     */
    private static String principalName(Principal principal) {
        return principal != null ? sanitize(principal.getName()) : "anonymous";
    }

}
