package com.onec.log.server.security;

import com.github.benmanes.caffeine.cache.Ticker;
import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.config.SecurityProperties;
import com.onec.log.server.util.ClientIpResolver;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LoginAttemptServiceTest {

    private static final String EXISTING_USER = "admin";

    /** Advanced by the tests; Awaitility is not on this module's classpath and sleeping is not an option. */
    private final AtomicLong nanos = new AtomicLong();
    private final AtomicLong millis = new AtomicLong(Instant.parse("2026-08-17T10:00:00Z").toEpochMilli());

    private SecurityProperties properties;
    private UserCredentialsStore credentialsStore;
    private MeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        properties = new SecurityProperties();
        properties.getLockout().setMaxAttempts(3);
        properties.getLockout().setWindow(Duration.ofMinutes(15));
        properties.getLockout().setLockoutDuration(Duration.ofMinutes(15));

        credentialsStore = mock(UserCredentialsStore.class);
        when(credentialsStore.loadAll()).thenReturn(List.of(
                new UserCredentials(EXISTING_USER, "hash", UserRole.ADMIN, true)));
        meterRegistry = new SimpleMeterRegistry();
    }

    private LoginAttemptService service() {
        Ticker ticker = nanos::get;
        Clock clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(millis.get());
            }
        };
        return new LoginAttemptService(properties, credentialsStore,
                new AuditLogger(new ClientIpResolver(false)), meterRegistry, ticker, clock);
    }

    private void advance(Duration duration) {
        nanos.addAndGet(duration.toNanos());
        millis.addAndGet(duration.toMillis());
    }

    @Test
    void locksAfterThreshold() {
        LoginAttemptService service = service();

        service.recordFailure(EXISTING_USER, "10.0.0.1");
        service.recordFailure(EXISTING_USER, "10.0.0.1");
        assertThat(service.isLocked(EXISTING_USER)).isFalse();

        service.recordFailure(EXISTING_USER, "10.0.0.1");
        assertThat(service.isLocked(EXISTING_USER)).isTrue();
    }

    @Test
    void successResetsTheCounter() {
        LoginAttemptService service = service();

        service.recordFailure(EXISTING_USER, null);
        service.recordFailure(EXISTING_USER, null);
        service.recordSuccess(EXISTING_USER);
        service.recordFailure(EXISTING_USER, null);
        service.recordFailure(EXISTING_USER, null);

        assertThat(service.isLocked(EXISTING_USER)).isFalse();
    }

    @Test
    void failuresOlderThanTheWindowDoNotCount() {
        LoginAttemptService service = service();

        service.recordFailure(EXISTING_USER, null);
        service.recordFailure(EXISTING_USER, null);
        advance(Duration.ofMinutes(16));
        service.recordFailure(EXISTING_USER, null);

        assertThat(service.isLocked(EXISTING_USER)).isFalse();
    }

    @Test
    void lockExpiresAfterLockoutDuration() {
        LoginAttemptService service = lockedService();

        advance(Duration.ofMinutes(14));
        assertThat(service.isLocked(EXISTING_USER)).isTrue();

        advance(Duration.ofMinutes(2));
        assertThat(service.isLocked(EXISTING_USER)).isFalse();
    }

    /**
     * Счётчики живут в кеше с {@code expireAfterWrite = window}, а блокировка — в отдельной карте.
     * Если бы они делили кеш, при {@code lockout-duration > window} запись выселялась бы раньше
     * срока и аккаунт разблокировался бы сам.
     */
    @Test
    void lockOutlivesTheCounterWindow() {
        properties.getLockout().setWindow(Duration.ofMinutes(5));
        properties.getLockout().setLockoutDuration(Duration.ofHours(1));
        LoginAttemptService service = lockedService();

        advance(Duration.ofMinutes(30));

        assertThat(service.isLocked(EXISTING_USER)).isTrue();
    }

    /**
     * {@code findByUsername} регистрозависим, поэтому без свёртки атакующий получил бы отдельный
     * бюджет на каждую форму написания, а блокировка реального аккаунта не наступила бы никогда.
     */
    @Test
    void caseVariantsShareOneCounterAndLockTheRealAccount() {
        LoginAttemptService service = service();

        service.recordFailure("ADMIN", null);
        service.recordFailure("Admin", null);
        service.recordFailure("aDmIn", null);

        assertThat(service.isLocked(EXISTING_USER)).isTrue();
    }

    @Test
    void activeLockIsNotExtended() {
        LoginAttemptService service = lockedService();

        advance(Duration.ofMinutes(10));
        service.recordFailure(EXISTING_USER, null);
        service.recordFailure(EXISTING_USER, null);
        service.recordFailure(EXISTING_USER, null);

        advance(Duration.ofMinutes(6));
        assertThat(service.isLocked(EXISTING_USER))
                .as("hammering a locked account must not push the deadline")
                .isFalse();
    }

    /**
     * Обход через вытеснение: флуд несуществующими именами не должен выбрасывать запись о
     * блокировке реального аккаунта, поэтому блокировки не хранятся в вытесняемом кеше.
     */
    @Test
    void unknownNamesNeverProduceALock() {
        LoginAttemptService service = service();

        for (int i = 0; i < 10; i++) {
            service.recordFailure("ghost" + i, null);
        }

        assertThat(service.isLocked("ghost0")).isFalse();
        assertThat(service.isLocked("ghost9")).isFalse();
    }

    @Test
    void disabledLockoutNeverLocks() {
        properties.getLockout().setEnabled(false);
        LoginAttemptService service = service();

        for (int i = 0; i < 10; i++) {
            service.recordFailure(EXISTING_USER, null);
        }

        assertThat(service.isLocked(EXISTING_USER)).isFalse();
    }

    @Test
    void publishesMetrics() {
        LoginAttemptService service = lockedService();

        assertThat(meterRegistry.find("onec.log.auth.failures").counter()).isNotNull();
        assertThat(meterRegistry.find("onec.log.auth.failures").counter().count()).isEqualTo(3.0);
        assertThat(meterRegistry.find("onec.log.auth.lockouts").counter().count()).isEqualTo(1.0);
        assertThat(service.isLocked(EXISTING_USER)).isTrue();
    }

    @Test
    void storeFailureDoesNotBreakAuthentication() {
        when(credentialsStore.loadAll()).thenThrow(new IllegalStateException("users file unreadable"));
        LoginAttemptService service = service();

        service.recordFailure(EXISTING_USER, null);
        service.recordFailure(EXISTING_USER, null);
        service.recordFailure(EXISTING_USER, null);

        assertThat(service.isLocked(EXISTING_USER)).isFalse();
    }

    private LoginAttemptService lockedService() {
        LoginAttemptService service = service();
        for (int i = 0; i < properties.getLockout().getMaxAttempts(); i++) {
            service.recordFailure(EXISTING_USER, null);
        }
        return service;
    }
}
