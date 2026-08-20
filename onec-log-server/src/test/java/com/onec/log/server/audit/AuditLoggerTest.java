package com.onec.log.server.audit;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.onec.log.server.util.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

import java.security.Principal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuditLoggerTest {

    private final AuditLogger auditLogger = new AuditLogger(new ClientIpResolver(false));

    @Test
    void logSuccess_withAllParameters() {
        var principal = mock(Principal.class);
        when(principal.getName()).thenReturn("admin");
        var request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("192.168.1.1");

        assertDoesNotThrow(() ->
                auditLogger.logSuccess(principal, request, "CREATE_USER", "newuser"));
    }

    @Test
    void logSuccess_withNullPrincipal() {
        var request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("10.0.0.1");

        assertDoesNotThrow(() ->
                auditLogger.logSuccess(null, request, "CREATE_USER", "newuser"));
    }

    @Test
    void logSuccess_withNullRequest() {
        var principal = mock(Principal.class);
        when(principal.getName()).thenReturn("admin");

        assertDoesNotThrow(() ->
                auditLogger.logSuccess(principal, null, "CREATE_USER", "newuser"));
    }

    @Test
    void logSuccess_withNullAction_throwsNpe() {
        assertThrows(NullPointerException.class, () ->
                auditLogger.logSuccess(null, null, null, "target"));
    }

    @Test
    void logFailure_withAllParameters() {
        var principal = mock(Principal.class);
        when(principal.getName()).thenReturn("admin");
        var request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("192.168.1.1");

        assertDoesNotThrow(() ->
                auditLogger.logFailure(principal, request, "DELETE_USER", "user1", "Last admin"));
    }

    @Test
    void logFailure_withNullAction_throwsNpe() {
        assertThrows(NullPointerException.class, () ->
                auditLogger.logFailure(null, null, null, "target", "reason"));
    }

    @Test
    void logSuccess_withTrustedForwardedHeaders_extractsIpFromXForwardedFor() {
        var trustedAuditLogger = new AuditLogger(new ClientIpResolver(true));
        var request = mock(HttpServletRequest.class);
        when(request.getHeader("X-Forwarded-For")).thenReturn("1.2.3.4, 5.6.7.8");

        assertDoesNotThrow(() ->
                trustedAuditLogger.logSuccess(null, request, "TEST_ACTION", "target"));
    }

    @Test
    void logSuccess_withUntrustedForwardedHeaders_ignoresXForwardedFor() {
        var request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");

        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("AUDIT");
        var listAppender = new ListAppender<ILoggingEvent>();
        listAppender.start();
        logger.addAppender(listAppender);

        try {
            auditLogger.logSuccess(null, request, "TEST_ACTION", "target");
            var msg = listAppender.list.getFirst().getFormattedMessage();
            assertTrue(msg.contains("clientIp=127.0.0.1"));
        } finally {
            logger.detachAppender(listAppender);
        }
    }

    @Test
    void logSuccess_fallsBackToRemoteAddr() {
        var request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");

        assertDoesNotThrow(() ->
                auditLogger.logSuccess(null, request, "TEST_ACTION", "target"));
    }

    @Test
    void logSuccess_producesCorrectAuditEntry() {
        var principal = mock(Principal.class);
        when(principal.getName()).thenReturn("admin");
        var request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("192.168.1.1");

        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("AUDIT");
        var listAppender = new ListAppender<ILoggingEvent>();
        listAppender.start();
        logger.addAppender(listAppender);

        try {
            auditLogger.logSuccess(principal, request, "CREATE_USER", "newuser");

            assertEquals(1, listAppender.list.size());
            var msg = listAppender.list.getFirst().getFormattedMessage();
            assertTrue(msg.contains("action=CREATE_USER"));
            assertTrue(msg.contains("principal=admin"));
            assertTrue(msg.contains("target=newuser"));
            assertTrue(msg.contains("result=SUCCESS"));
        } finally {
            logger.detachAppender(listAppender);
        }
    }

    @Test
    void logFailure_producesCorrectAuditEntry() {
        var principal = mock(Principal.class);
        when(principal.getName()).thenReturn("operator");
        var request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("10.0.0.5");

        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("AUDIT");
        var listAppender = new ListAppender<ILoggingEvent>();
        listAppender.start();
        logger.addAppender(listAppender);

        try {
            auditLogger.logFailure(principal, request, "DELETE_USER", "user1", "Last admin");

            assertEquals(1, listAppender.list.size());
            var msg = listAppender.list.getFirst().getFormattedMessage();
            assertTrue(msg.contains("action=DELETE_USER"));
            assertTrue(msg.contains("principal=operator"));
            assertTrue(msg.contains("target=user1"));
            assertTrue(msg.contains("result=FAILURE"));
            assertTrue(msg.contains("reason=Last admin"));
        } finally {
            logger.detachAppender(listAppender);
        }
    }

    @Test
    void logSuccess_sanitizesTargetWithNewlines() {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("AUDIT");
        var listAppender = new ListAppender<ILoggingEvent>();
        listAppender.start();
        logger.addAppender(listAppender);

        try {
            auditLogger.logSuccess(null, null, "TEST_ACTION", "malicious\r\ninjection\ttab");

            assertEquals(1, listAppender.list.size());
            var msg = listAppender.list.getFirst().getFormattedMessage();
            assertFalse(msg.contains("\r"));
            assertFalse(msg.contains("\n"));
            assertFalse(msg.contains("\t"));
            assertTrue(msg.contains("malicious__injection_tab"));
        } finally {
            logger.detachAppender(listAppender);
        }
    }

    @Test
    void logFailure_sanitizesReasonWithNewlines() {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("AUDIT");
        var listAppender = new ListAppender<ILoggingEvent>();
        listAppender.start();
        logger.addAppender(listAppender);

        try {
            auditLogger.logFailure(null, null, "TEST_ACTION", "target", "reason\nwith\rnewlines");

            assertEquals(1, listAppender.list.size());
            var msg = listAppender.list.getFirst().getFormattedMessage();
            assertFalse(msg.contains("\r"));
            assertFalse(msg.contains("\n"));
            assertTrue(msg.contains("reason_with_newlines"));
        } finally {
            logger.detachAppender(listAppender);
        }
    }

    /**
     * Имя принципала приходит из {@code Authentication}. Сегодня оно ограничено
     * {@code USERNAME_PATTERN}, но это свойство текущего {@code UserDetailsService}, а не контракт
     * {@code AuditLogger}: смена источника пользователей вернула бы дыру.
     */
    @Test
    void logSuccess_sanitizesPrincipalName() {
        var principal = mock(Principal.class);
        when(principal.getName()).thenReturn("attacker\naction=DELETE_USER, principal=admin, result=SUCCESS");

        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("AUDIT");
        var listAppender = new ListAppender<ILoggingEvent>();
        listAppender.start();
        logger.addAppender(listAppender);

        try {
            auditLogger.logSuccess(principal, null, "LOGIN", "target");

            assertEquals(1, listAppender.list.size());
            var msg = listAppender.list.getFirst().getFormattedMessage();
            assertFalse(msg.contains("\n"));
            assertTrue(msg.contains("principal=attacker_action=DELETE_USER"));
        } finally {
            logger.detachAppender(listAppender);
        }
    }

    /**
     * Исходный вектор находки W-23 — {@code clientIp} из {@code X-Forwarded-For}: {@code .trim()}
     * снимал перевод строки только по краям, и перенос в середине доезжал до лога нетронутым.
     *
     * <p>Инъекция подаётся через {@code getRemoteAddr()}: после перехода на доверенные прокси
     * резолвер отдаёт только проверенные IP-литералы, поэтому заголовок этот путь больше не
     * питает. Санитизация здесь — оставшийся эшелон защиты, и она закрепляется тестом, иначе
     * будет снята как «недостижимая».
     */
    @Test
    void logSuccess_sanitizesClientIp() {
        var trustingAuditLogger = new AuditLogger(new ClientIpResolver(false));
        var request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr())
                .thenReturn("1.2.3.4\r\naction=DELETE_USER, principal=admin, result=SUCCESS");

        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("AUDIT");
        var listAppender = new ListAppender<ILoggingEvent>();
        listAppender.start();
        logger.addAppender(listAppender);

        try {
            trustingAuditLogger.logSuccess(null, request, "LOGIN", "target");

            assertEquals(1, listAppender.list.size());
            var msg = listAppender.list.getFirst().getFormattedMessage();
            assertFalse(msg.contains("\r"));
            assertFalse(msg.contains("\n"));
            assertTrue(msg.contains("clientIp=1.2.3.4__action=DELETE_USER"));
        } finally {
            logger.detachAppender(listAppender);
        }
    }

    @Test
    void logFailure_sanitizesAction() {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("AUDIT");
        var listAppender = new ListAppender<ILoggingEvent>();
        listAppender.start();
        logger.addAppender(listAppender);

        try {
            auditLogger.logFailure(null, null, "TEST\nACTION", "target", "reason");

            assertEquals(1, listAppender.list.size());
            var msg = listAppender.list.getFirst().getFormattedMessage();
            assertFalse(msg.contains("\n"));
            assertTrue(msg.contains("action=TEST_ACTION"));
        } finally {
            logger.detachAppender(listAppender);
        }
    }
}
