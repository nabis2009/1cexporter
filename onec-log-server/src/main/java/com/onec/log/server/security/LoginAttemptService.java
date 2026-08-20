package com.onec.log.server.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.config.SecurityProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Locks an account after repeated failed logins.
 *
 * <p><strong>Keyed by user name.</strong> BCrypt at cost 12 slows a guess down but never stops it,
 * and the per-IP rate limiter is optional, disabled by default, and side-stepped by rotating the
 * source address. An online guess, on the other hand, must keep naming the same account — so that
 * is what the counter is attached to.
 *
 * <p><strong>Two structures, on purpose.</strong> Failure counters live in an evictable cache;
 * lock state lives in a plain map, and only for accounts that actually exist. Keeping both in one
 * bounded cache would hand an attacker a way out: flooding random user names evicts the entry
 * recording a real account's lock. Restricting the map to existing accounts bounds it by the size
 * of {@code users.json} instead — and {@link #isLocked} is only ever consulted for a name that was
 * just found in the store. The split also removes the expiry mismatch: a counter cache expiring on
 * {@code window} cannot drop a lock that is supposed to last {@code lockoutDuration}.
 *
 * <p><strong>Names are folded to lower case.</strong> {@code UserCredentialsStore} compares them
 * case-sensitively, so without folding {@code Admin} and {@code admin} would each get their own
 * budget; and since a lock is only recorded for an account that exists, existence is resolved
 * case-insensitively too — otherwise an attacker who always sends {@code ADMIN} would fill a
 * counter that never turns into a lock.
 *
 * <p><strong>An active lock is never extended.</strong> Otherwise anyone could keep an
 * administrator locked out indefinitely by hammering the endpoint.
 *
 * <p><strong>State is in memory.</strong> Persisting it to {@code users.json} would let an
 * unauthenticated caller drive a disk write per failed guess, through the same lock that serves
 * reads — a DoS amplifier, and directly at odds with the file hardening in this same sprint.
 * A restart therefore clears locks; that is the documented recovery path (see
 * {@code docs/RUNBOOKS.md}). Residual side channel, also deliberate: a locked account answers
 * faster than a live one, because the check runs before any password comparison.
 */
@Component
public class LoginAttemptService {

    private static final Logger log = LoggerFactory.getLogger(LoginAttemptService.class);

    private static final String AUDIT_ACCOUNT_LOCKED = "ACCOUNT_LOCKED";
    private static final int MAX_TRACKED_NAMES = 10_000;

    private final Cache<String, Integer> failures;
    private final Map<String, Instant> lockedUntil = new ConcurrentHashMap<>();
    private final UserCredentialsStore credentialsStore;
    private final AuditLogger auditLogger;
    private final Clock clock;
    private final boolean enabled;
    private final int maxAttempts;
    private final Duration lockoutDuration;
    private final Counter failureCounter;
    private final Counter lockoutCounter;

    @Autowired
    public LoginAttemptService(SecurityProperties securityProperties,
                               UserCredentialsStore credentialsStore,
                               AuditLogger auditLogger,
                               MeterRegistry meterRegistry) {
        this(securityProperties, credentialsStore, auditLogger, meterRegistry,
                Ticker.systemTicker(), Clock.systemUTC());
    }

    /**
     * @param ticker Caffeine time source, injected so the window can be advanced in tests —
     *               Awaitility is not on this module's test classpath, and sleeping for the real
     *               window would make the suite unusable
     * @param clock  time source for lock expiry, injected for the same reason
     */
    LoginAttemptService(SecurityProperties securityProperties,
                        UserCredentialsStore credentialsStore,
                        AuditLogger auditLogger,
                        MeterRegistry meterRegistry,
                        Ticker ticker,
                        Clock clock) {
        Objects.requireNonNull(securityProperties, "securityProperties must not be null");
        this.credentialsStore = Objects.requireNonNull(credentialsStore, "credentialsStore must not be null");
        this.auditLogger = Objects.requireNonNull(auditLogger, "auditLogger must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");

        SecurityProperties.Lockout lockout = securityProperties.getLockout();
        this.enabled = lockout.isEnabled();
        this.maxAttempts = lockout.getMaxAttempts();
        this.lockoutDuration = lockout.getLockoutDuration();
        this.failures = Caffeine.newBuilder()
                .maximumSize(MAX_TRACKED_NAMES)
                .expireAfterWrite(lockout.getWindow())
                .ticker(ticker)
                .build();

        this.failureCounter = Counter.builder("onec.log.auth.failures")
                .description("Failed authentication attempts")
                .register(meterRegistry);
        this.lockoutCounter = Counter.builder("onec.log.auth.lockouts")
                .description("Accounts locked after repeated failed authentication attempts")
                .register(meterRegistry);
    }

    /**
     * @param username the name as supplied by the caller
     * @return whether authentication must be refused regardless of the password
     */
    public boolean isLocked(String username) {
        if (!enabled || username == null) {
            return false;
        }
        String key = key(username);
        Instant until = lockedUntil.get(key);
        if (until == null) {
            return false;
        }
        if (until.isAfter(Instant.now(clock))) {
            return true;
        }
        lockedUntil.remove(key, until);
        return false;
    }

    /**
     * Records a failed authentication attempt, locking the account once the threshold is crossed.
     *
     * @param username the name the caller authenticated as; unknown names are counted too, which
     *                 costs one cache entry and avoids branching on existence before the threshold
     * @param clientIp the peer address for the audit record, may be {@code null}
     */
    public void recordFailure(String username, String clientIp) {
        if (!enabled || username == null) {
            return;
        }
        failureCounter.increment();

        String key = key(username);
        if (isLocked(username)) {
            return; // never extend an active lock
        }

        int count = failures.asMap().merge(key, 1, Integer::sum);
        if (count < maxAttempts || !accountExists(key)) {
            return;
        }

        Instant until = Instant.now(clock).plus(lockoutDuration);
        lockedUntil.put(key, until);
        failures.invalidate(key);
        lockoutCounter.increment();
        log.warn("Account {} locked until {} after {} failed attempts", key, until, count);
        auditLogger.logSecurityEvent(AUDIT_ACCOUNT_LOCKED, key, clientIp,
                "Too many failed attempts: " + count);
    }

    /** Clears the counter and any lock for a successful authentication. */
    public void recordSuccess(String username) {
        if (username == null) {
            return;
        }
        String key = key(username);
        failures.invalidate(key);
        lockedUntil.remove(key);
    }

    /**
     * Existence is resolved case-insensitively so that attempts against {@code ADMIN} lock
     * {@code admin} — the counter is keyed the same way, and a lock that never materializes would
     * make the whole mechanism unreachable for an attacker who varies the casing.
     */
    private boolean accountExists(String key) {
        try {
            return credentialsStore.loadAll().stream()
                    .anyMatch(user -> key.equals(key(user.username())));
        } catch (RuntimeException e) {
            log.warn("Could not check whether {} exists while applying lockout: {}", key, e.toString());
            return false;
        }
    }

    private static String key(String username) {
        return username.toLowerCase(Locale.ROOT);
    }
}
