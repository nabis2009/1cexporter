/**
 * Exception hierarchy for 1C:Enterprise event log processing.
 *
 * <p>All exceptions in this package extend {@link com.onec.log.core.exception.OnecLogException},
 * providing a unified exception hierarchy for the entire application.
 *
 * <h2>Exception Types</h2>
 * <ul>
 *   <li>{@link com.onec.log.core.exception.OnecLogException} - base exception for all errors</li>
 *   <li>{@link com.onec.log.core.exception.StorageException} - storage backend failures (ClickHouse, Elasticsearch)</li>
 *   <li>{@link com.onec.log.core.exception.LogParseException} - invalid or corrupted log file format</li>
 *   <li>{@link com.onec.log.core.exception.LogFileNotFoundException} - missing .lgp/.lgf files</li>
 *   <li>{@link com.onec.log.core.exception.ConfigurationException} - invalid configuration parameters</li>
 *   <li>{@link com.onec.log.core.exception.EventLogReaderTimeoutException} - timeout waiting for new events</li>
 * </ul>
 *
 * <h2>Exception Handling Strategy</h2>
 * <p>All exceptions extend {@link RuntimeException} through {@link com.onec.log.core.exception.OnecLogException}.
 * {@link com.onec.log.core.exception.StorageException} signals storage backend failures and should
 * be caught for retry logic or failover scenarios.
 *
 * @see com.onec.log.core
 * @see com.onec.log.model
 */
package com.onec.log.core.exception;
