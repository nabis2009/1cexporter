package com.onec.log.server.service;

/**
 * Thrown when persisting server-managed JSON state (storages, exporter registrations, or
 * configuration) to disk fails.
 *
 * <p>Distinct from {@code StorageException} (raised by the export backends on the query/health
 * paths) so it can be mapped to HTTP 503 without affecting backend-error handling. Surfacing it
 * lets the API report that a change was not durably saved instead of returning a false success.
 */
public class PersistenceException extends RuntimeException {

    public PersistenceException(String message, Throwable cause) {
        super(message, cause);
    }

    /** For refusals that have no underlying failure to report — the write was never attempted. */
    public PersistenceException(String message) {
        super(message);
    }
}
