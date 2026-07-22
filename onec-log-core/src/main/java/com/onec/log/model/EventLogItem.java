package com.onec.log.model;

import lombok.Value;
import lombok.With;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.LocalDateTime;

/**
 * Immutable representation of a single 1C:Enterprise event log entry.
 *
 * <p>Contains all fields from a parsed .lgp event: timestamp, user context,
 * transaction info, severity, metadata reference, and data payload.
 *
 * <p>Instances are created by the converter layer and consumed by storage writers.
 *
 * @see com.onec.log.core.EventLogWriter
 * @see com.onec.log.core.EventLogReader
 */
@Value
public class EventLogItem {
    @NotNull String fileName;
    long endPosition;
    long lgfEndPosition;
    @With
    long id;
    @NotNull LocalDateTime dateTime;
    @NotNull TransactionStatus transactionStatus;
    @Nullable LocalDateTime transactionDateTime;
    long transactionNumber;
    @Nullable String userUuid;
    @Nullable String user;
    @Nullable String computer;
    @Nullable String application;
    long connection;
    @Nullable String event;
    @NotNull Severity severity;
    @Nullable String comment;
    @Nullable String metadataUuid;
    @Nullable String metadata;
    @Nullable String data;
    @Nullable String dataPresentation;
    @Nullable String server;
    int mainPort;
    int addPort;
    long session;
}
