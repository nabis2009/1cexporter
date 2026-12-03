package com.onec.log.exporter.auth;

import org.jetbrains.annotations.Nullable;

import java.time.Duration;

/**
 * A node that carries a per-request deadline for writes.
 *
 * <p>Implemented by the HTTP push backends (Loki, Alloy, VictoriaLogs). Kept as a narrow interface
 * rather than a field on {@code AbstractStorageNode} because the bulk backends do not have the
 * concept, and because it lets {@code AbstractHttpStorage} validate the value generically — same
 * shape as {@link BearerAuthConfigurable}.
 */
public interface ResponseTimeoutConfigurable {

    /**
     * Returns the configured per-request deadline, or {@code null} when unset.
     *
     * <p>{@code null} means "not configured" and makes the storage fall back to its
     * {@code batchTimeout}; see {@code AbstractHttpStorage#effectiveRequestTimeout}.
     */
    @Nullable
    Duration getResponseTimeout();
}
