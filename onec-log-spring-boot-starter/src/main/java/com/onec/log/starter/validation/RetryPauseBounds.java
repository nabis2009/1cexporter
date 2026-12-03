package com.onec.log.starter.validation;

/**
 * Bounds of the exporter retry pause — its base and its ceiling — as seen by
 * {@link ValidRetryPauseBounds}. The getters keep the property keys' names
 * ({@code restart-delay-sec}, {@code max-restart-delay-sec}); the type is named after the concept.
 *
 * <p>An interface rather than the properties class itself, so that this package does not depend on
 * {@code com.onec.log.starter.properties} — the same split as {@link StorageConfig}.
 */
public interface RetryPauseBounds {

    int getRestartDelaySec();

    int getMaxRestartDelaySec();
}
