/**
 * Domain model classes for 1C:Enterprise event log data.
 *
 * <p>This package contains immutable value objects representing
 * event log entries and related structures.
 *
 * <h2>Primary Models</h2>
 * <ul>
 *   <li>{@link com.onec.log.model.EventLogItem} - a single event log entry with 20+ fields</li>
 *   <li>{@link com.onec.log.model.EventLogPosition} - cursor state for resumable reads</li>
 *   <li>{@link com.onec.log.model.BracketsNode} - AST representation from binary parser</li>
 * </ul>
 *
 * <h2>Enumerations</h2>
 * <ul>
 *   <li>{@link com.onec.log.model.Severity} - event severity levels (Information, Warning, Error, Note)</li>
 *   <li>{@link com.onec.log.model.TransactionStatus} - transaction state markers</li>
 *   <li>{@link com.onec.log.model.ObjectType} - metadata object types</li>
 * </ul>
 *
 * <h2>Immutability</h2>
 * <p>All model classes use Lombok {@code @Value} annotation to ensure immutability.
 * This makes them safe for concurrent access and suitable for use in multi-threaded
 * export pipelines.
 *
 * @see com.onec.log.core
 * @see com.onec.log.core.exception
 */
package com.onec.log.model;
