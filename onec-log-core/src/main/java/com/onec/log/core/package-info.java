/**
 * Core interfaces and configuration for 1C:Enterprise event log export.
 *
 * <p>This package defines the primary abstractions for reading and writing
 * event log data. The design follows the producer-consumer pattern with
 * pluggable storage backends.
 *
 * <h2>Key Interfaces</h2>
 * <ul>
 *   <li>{@link com.onec.log.core.EventLogReader} - reads events from binary .lgp files</li>
 *   <li>{@link com.onec.log.core.EventLogWriter} - writes events to storage backends</li>
 *   <li>{@link com.onec.log.core.EventLogPositionReader} - retrieves cursor position for crash recovery</li>
 *   <li>{@link com.onec.log.core.EventLogReaderFactory} - creates reader instances</li>
 *   <li>{@link com.onec.log.core.EventLogQueryService} - ad-hoc queries against exported events</li>
 * </ul>
 *
 * <h2>Configuration</h2>
 * <p>{@link com.onec.log.core.EventLogExporterSettings} provides all tunable parameters
 * including batch sizes, parallelism, and timeouts.
 *
 * <h2>Enumerations</h2>
 * <ul>
 *   <li>{@link com.onec.log.core.StorageType} - supported storage backend types</li>
 * </ul>
 *
 * <h2>Concurrency</h2>
 * <p>{@link com.onec.log.core.CancellationToken} enables cooperative cancellation
 * of long-running read operations. When timeout occurs,
 * {@link com.onec.log.core.exception.EventLogReaderTimeoutException} is thrown.
 *
 * <h2>Query API</h2>
 * <p>The {@link com.onec.log.core.query} package provides criteria and result types
 * for ad-hoc search queries against exported events via {@link com.onec.log.core.EventLogQueryService}.
 *
 * @see com.onec.log.model
 * @see com.onec.log.core.exception
 * @see com.onec.log.core.query
 */
package com.onec.log.core;
