package com.onec.log.testkit;

import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class TestDataGenerator {

    /**
     * Default date-time for deterministic test data generation.
     * Use this constant across test utilities for consistency.
     */
    public static final LocalDateTime DEFAULT_DATE_TIME = LocalDateTime.of(2024, 1, 15, 10, 30, 0);

    private TestDataGenerator() {
        throw new UnsupportedOperationException("Utility class");
    }

    public static EventLogItem createMinimal() {
        return new EventLogItem(
                "test.lgp",
                0L,
                0L,
                0L,
                DEFAULT_DATE_TIME,
                TransactionStatus.COMMITTED,
                null,
                0L,
                null,
                null,
                null,
                null,
                0L,
                "TestEvent",
                Severity.INFORMATION,
                null,
                null,
                null,
                null,
                null,
                null,
                0,
                0,
                0L
        );
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for creating {@link EventLogItem} instances with custom field values.
     *
     * <p>This builder is designed for single-use: after calling {@link #build()},
     * subsequent calls to any setter or {@code build()} will throw {@link IllegalStateException}.
     *
     * <p><strong>Not thread-safe.</strong> This builder should not be shared between threads.
     *
     * @see #build()
     */
    public static class Builder {
        private String fileName = "test.lgp";
        private long endPosition = 0L;
        private long lgfEndPosition = 0L;
        private long id = 0L;
        private LocalDateTime dateTime = DEFAULT_DATE_TIME;
        private TransactionStatus transactionStatus = TransactionStatus.COMMITTED;
        private LocalDateTime transactionDateTime = null;
        private long transactionNumber = 0L;
        private String userUuid = null;
        private String user = "TestUser";
        private String computer = "TestComputer";
        private String application = "TestApp";
        private long connection = 0L;
        private String event = "TestEvent";
        private Severity severity = Severity.INFORMATION;
        private String comment = null;
        private String metadataUuid = null;
        private String metadata = null;
        private String data = null;
        private String dataPresentation = null;
        private String server = null;
        private int mainPort = 0;
        private int addPort = 0;
        private long session = 0L;
        private boolean built = false;

        private Builder() {
        }

        private void ensureNotBuilt() {
            if (built) {
                throw new IllegalStateException("Builder cannot be reused after build() is called");
            }
        }

        public Builder fileName(String fileName) {
            ensureNotBuilt();
            this.fileName = Objects.requireNonNull(fileName, "fileName must not be null");
            return this;
        }

        public Builder endPosition(long endPosition) {
            ensureNotBuilt();
            this.endPosition = endPosition;
            return this;
        }

        public Builder lgfEndPosition(long lgfEndPosition) {
            ensureNotBuilt();
            this.lgfEndPosition = lgfEndPosition;
            return this;
        }

        public Builder id(long id) {
            ensureNotBuilt();
            this.id = id;
            return this;
        }

        public Builder dateTime(LocalDateTime dateTime) {
            ensureNotBuilt();
            this.dateTime = Objects.requireNonNull(dateTime, "dateTime must not be null");
            return this;
        }

        public Builder transactionStatus(TransactionStatus transactionStatus) {
            ensureNotBuilt();
            this.transactionStatus = Objects.requireNonNull(transactionStatus, "transactionStatus must not be null");
            return this;
        }

        public Builder transactionDateTime(LocalDateTime transactionDateTime) {
            ensureNotBuilt();
            this.transactionDateTime = transactionDateTime;
            return this;
        }

        public Builder transactionNumber(long transactionNumber) {
            ensureNotBuilt();
            this.transactionNumber = transactionNumber;
            return this;
        }

        public Builder userUuid(String userUuid) {
            ensureNotBuilt();
            this.userUuid = userUuid;
            return this;
        }

        public Builder user(String user) {
            ensureNotBuilt();
            this.user = user;
            return this;
        }

        public Builder computer(String computer) {
            ensureNotBuilt();
            this.computer = computer;
            return this;
        }

        public Builder application(String application) {
            ensureNotBuilt();
            this.application = application;
            return this;
        }

        public Builder connection(long connection) {
            ensureNotBuilt();
            this.connection = connection;
            return this;
        }

        public Builder event(String event) {
            ensureNotBuilt();
            this.event = event;
            return this;
        }

        public Builder severity(Severity severity) {
            ensureNotBuilt();
            this.severity = severity;
            return this;
        }

        public Builder comment(String comment) {
            ensureNotBuilt();
            this.comment = comment;
            return this;
        }

        public Builder metadataUuid(String metadataUuid) {
            ensureNotBuilt();
            this.metadataUuid = metadataUuid;
            return this;
        }

        public Builder metadata(String metadata) {
            ensureNotBuilt();
            this.metadata = metadata;
            return this;
        }

        public Builder data(String data) {
            ensureNotBuilt();
            this.data = data;
            return this;
        }

        public Builder dataPresentation(String dataPresentation) {
            ensureNotBuilt();
            this.dataPresentation = dataPresentation;
            return this;
        }

        public Builder server(String server) {
            ensureNotBuilt();
            this.server = server;
            return this;
        }

        public Builder mainPort(int mainPort) {
            ensureNotBuilt();
            this.mainPort = mainPort;
            return this;
        }

        public Builder addPort(int addPort) {
            ensureNotBuilt();
            this.addPort = addPort;
            return this;
        }

        public Builder session(long session) {
            ensureNotBuilt();
            this.session = session;
            return this;
        }

        public EventLogItem build() {
            ensureNotBuilt();
            built = true;
            return new EventLogItem(
                    fileName,
                    endPosition,
                    lgfEndPosition,
                    id,
                    dateTime,
                    transactionStatus,
                    transactionDateTime,
                    transactionNumber,
                    userUuid,
                    user,
                    computer,
                    application,
                    connection,
                    event,
                    severity,
                    comment,
                    metadataUuid,
                    metadata,
                    data,
                    dataPresentation,
                    server,
                    mainPort,
                    addPort,
                    session
            );
        }
    }

    public static List<EventLogItem> generateBatch(int count) {
        return generateBatch(count, DEFAULT_DATE_TIME);
    }

    public static List<EventLogItem> generateBatch(int count, LocalDateTime baseDateTime) {
        if (count < 0) {
            throw new IllegalArgumentException("count must not be negative: " + count);
        }
        Objects.requireNonNull(baseDateTime, "baseDateTime must not be null");
        List<EventLogItem> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(builder()
                .event("Event_" + i)
                .dateTime(baseDateTime.plusSeconds(i))
                .build());
        }
        return list;
    }
}
