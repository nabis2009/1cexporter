package com.onec.log.server.service;

import com.onec.log.core.util.CredentialMasker;
import org.jetbrains.annotations.Nullable;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-memory store for synchronous registration launch failures (#97).
 *
 * <p>Covers the failure class where a registration fails before any exporter key is created — for
 * example, a cluster folder registration whose directory is not mounted yet at startup or on PUT
 * ({@code ConfigurationException("Cluster folder does not exist")}). Following ADR-0004, this is a
 * runtime observation rather than operator intent, so it lives in memory instead of
 * {@code exporters.json}.
 *
 * <p>Reasons are masked via {@link CredentialMasker} on write so every surface ({@code /api/status},
 * {@code /api/exporters}) renders the same sanitized text.
 */
@Component
public class RegistrationLaunchFailureStore {

    /**
     * Recorded synchronous launch failure of a registration.
     *
     * @param registrationId registration identifier
     * @param target         human-readable target (cluster folder path or direct exporter name/path)
     * @param storageIds     bound storage identifiers at the time of failure
     * @param maskedReason   failure reason already sanitized via {@link CredentialMasker}
     * @param since          timestamp of the first failure in the current streak
     * @param lastAttempt    timestamp of the most recent failed launch attempt
     * @param attempts       consecutive failed launch attempts
     */
    public record Failure(String registrationId,
                          String target,
                          List<String> storageIds,
                          String maskedReason,
                          Instant since,
                          Instant lastAttempt,
                          int attempts) {
    }

    private final Map<String, Failure> failures = new ConcurrentHashMap<>();
    private final Clock clock;

    public RegistrationLaunchFailureStore() {
        this(Clock.systemUTC());
    }

    RegistrationLaunchFailureStore(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Records or updates a launch failure for a registration.
     *
     * @return {@code true} if this is a new failure or the reason changed since the previous attempt
     */
    public boolean recordFailure(String registrationId,
                                 @Nullable String target,
                                 @Nullable List<String> storageIds,
                                 Throwable cause) {
        Objects.requireNonNull(registrationId, "registrationId must not be null");
        Objects.requireNonNull(cause, "cause must not be null");

        String resolvedTarget = (target != null && !target.isBlank()) ? target : registrationId;
        List<String> resolvedStorageIds = storageIds != null
                ? storageIds.stream().filter(Objects::nonNull).toList()
                : List.of();
        String maskedReason = CredentialMasker.mask(formatReason(cause));
        Instant now = clock.instant();
        AtomicBoolean changed = new AtomicBoolean(false);

        failures.compute(registrationId, (_, existing) -> {
            if (existing == null) {
                changed.set(true);
                return new Failure(registrationId, resolvedTarget, resolvedStorageIds,
                        maskedReason, now, now, 1);
            }
            if (!Objects.equals(existing.maskedReason(), maskedReason)) {
                changed.set(true);
            }
            return new Failure(registrationId, resolvedTarget, resolvedStorageIds,
                    maskedReason, existing.since(), now, existing.attempts() + 1);
        });
        return changed.get();
    }

    /** Clears any recorded launch failure once the registration launches, is disabled, or is deleted. */
    public void clearFailure(@Nullable String registrationId) {
        if (registrationId != null) {
            failures.remove(registrationId);
        }
    }

    /** Retains failures only for registrations that are still present and enabled. */
    public void retainOnly(java.util.Set<String> activeRegistrationIds) {
        Objects.requireNonNull(activeRegistrationIds, "activeRegistrationIds must not be null");
        failures.keySet().retainAll(activeRegistrationIds);
    }

    public Optional<Failure> findById(@Nullable String registrationId) {
        return registrationId == null ? Optional.empty() : Optional.ofNullable(failures.get(registrationId));
    }

    public Map<String, Failure> findAll() {
        return Map.copyOf(failures);
    }

    public int count() {
        return failures.size();
    }

    /**
     * Formats the deepest link in the cause chain that carries its own message (same rule as
     * {@code ExportersManager} in ADR-0004 / #110).
     */
    static String formatReason(Throwable cause) {
        Throwable chosen = cause;
        Throwable deepest = cause;
        int depth = 0;
        for (Throwable current = cause; current != null && depth < 32; current = current.getCause(), depth++) {
            deepest = current;
            if (hasOwnMessage(current)) {
                chosen = current;
            }
        }
        String message = hasOwnMessage(chosen) ? chosen.getMessage() : null;
        if (message != null) {
            return chosen.getClass().getSimpleName() + ": " + message;
        }
        return deepest.getClass().getSimpleName();
    }

    private static boolean hasOwnMessage(Throwable t) {
        String message = t.getMessage();
        if (message == null || message.isBlank()) {
            return false;
        }
        Throwable cause = t.getCause();
        return cause == null || !message.equals(cause.toString());
    }
}
