package com.onec.log.server.service;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Result of a storage connection test.
 *
 * @param status the connection status (e.g. "CONNECTED", "ERROR", "UNKNOWN")
 * @param lastError the error message if the test failed, {@code null} on success
 * @param responseTimeMs round-trip time in milliseconds, {@code null} if not measured
 */
public record ConnectionResult(@NotNull String status, @Nullable String lastError,
                               @Nullable Long responseTimeMs) {

    static final String STATUS_CONNECTED = "CONNECTED";
    static final String STATUS_ERROR = "ERROR";
    static final String STATUS_UNKNOWN = "UNKNOWN";

    public ConnectionResult(@NotNull String status, @Nullable String lastError) {
        this(status, lastError, null);
    }

    public ConnectionResult {
        java.util.Objects.requireNonNull(status, "status must not be null");
    }
}
