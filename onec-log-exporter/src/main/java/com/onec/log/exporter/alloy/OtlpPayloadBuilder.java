package com.onec.log.exporter.alloy;

import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.logs.v1.SeverityNumber;
import io.opentelemetry.proto.resource.v1.Resource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.GZIPOutputStream;

/**
 * Builds OTLP ExportLogsServiceRequest protobuf payloads from EventLogItem batches.
 *
 * <p>Maps 1C event log fields to OTLP LogRecord structure:
 * <ul>
 *   <li>Resource attributes: service.name, service.namespace, db.system, db.name + custom</li>
 *   <li>LogRecord: timeUnixNano, severityNumber, severityText, body, attributes</li>
 *   <li>LogRecord attributes: prefixed with "onec." for vendor-specific fields</li>
 * </ul>
 */
public final class OtlpPayloadBuilder {

    private static final String SERVICE_NAME = "1c-eventlog";
    private static final String DB_SYSTEM = "1c-enterprise";
    private static final String SCOPE_NAME = "com.onec.log.exporter";

    private OtlpPayloadBuilder() {
    }

    /**
     * Builds an OTLP ExportLogsServiceRequest from a batch of events.
     *
     * @param items the event log items; must not be null
     * @param databaseName the 1C database name; may be null
     * @param resourceAttributes custom resource attributes; may be null
     * @return serialized protobuf bytes
     */
    public static byte[] buildPayload(List<EventLogItem> items, String databaseName,
                                       Map<String, String> resourceAttributes) {
        Objects.requireNonNull(items, "items must not be null");

        ExportLogsServiceRequest.Builder requestBuilder = ExportLogsServiceRequest.newBuilder();

        if (items.isEmpty()) {
            return requestBuilder.build().toByteArray();
        }

        Resource resource = buildResource(databaseName, resourceAttributes);
        ScopeLogs.Builder scopeLogsBuilder = ScopeLogs.newBuilder()
                .setScope(InstrumentationScope.newBuilder()
                        .setName(SCOPE_NAME)
                        .build());

        for (EventLogItem item : items) {
            scopeLogsBuilder.addLogRecords(buildLogRecord(item));
        }

        ResourceLogs resourceLogs = ResourceLogs.newBuilder()
                .setResource(resource)
                .addScopeLogs(scopeLogsBuilder.build())
                .build();

        return requestBuilder.addResourceLogs(resourceLogs).build().toByteArray();
    }

    /**
     * Compresses data using GZIP.
     *
     * @param data the data to compress; must not be null
     * @return GZIP-compressed bytes
     */
    public static byte[] compressGzip(byte[] data) {
        Objects.requireNonNull(data, "data must not be null");
        try {
            var baos = new ByteArrayOutputStream(Math.max(32, data.length / 4));
            try (var gzip = new GZIPOutputStream(baos)) {
                gzip.write(data);
            }
            return baos.toByteArray();
        } catch (IOException e) {
            throw new AlloyStorageException("Failed to compress payload with GZIP", e);
        }
    }

    static Resource buildResource(String databaseName, Map<String, String> customAttributes) {
        Resource.Builder resourceBuilder = Resource.newBuilder()
                .addAttributes(stringKeyValue("service.name", SERVICE_NAME))
                .addAttributes(stringKeyValue("db.system", DB_SYSTEM));

        String dbName = databaseName != null && !databaseName.isEmpty() ? databaseName : "unknown";
        resourceBuilder.addAttributes(stringKeyValue("service.namespace", dbName));
        resourceBuilder.addAttributes(stringKeyValue("db.name", dbName));

        if (customAttributes != null) {
            customAttributes.forEach((key, value) ->
                    resourceBuilder.addAttributes(stringKeyValue(key, value)));
        }

        return resourceBuilder.build();
    }

    static LogRecord buildLogRecord(EventLogItem item) {
        LogRecord.Builder builder = LogRecord.newBuilder();

        // Timestamp
        if (item.getDateTime() != null) {
            builder.setTimeUnixNano(toNanos(item.getDateTime()));
        }

        // Severity
        SeverityNumber severityNumber = mapSeverity(item.getSeverity());
        builder.setSeverityNumber(severityNumber);
        builder.setSeverityText(item.getSeverity() != null
                ? item.getSeverity().getValue()
                : "");

        // Body: comment → dataPresentation → empty
        String body = "";
        if (item.getComment() != null && !item.getComment().isEmpty()) {
            body = item.getComment();
        } else if (item.getDataPresentation() != null && !item.getDataPresentation().isEmpty()) {
            body = item.getDataPresentation();
        }
        builder.setBody(AnyValue.newBuilder()
                .setStringValue(body)
                .build());

        // Attributes
        addStringAttribute(builder, "onec.event", item.getEvent());
        addStringAttribute(builder, "onec.user", item.getUser());
        addStringAttribute(builder, "onec.user.uuid", item.getUserUuid());
        addStringAttribute(builder, "onec.computer", item.getComputer());
        addStringAttribute(builder, "onec.application", item.getApplication());
        addIntAttribute(builder, "onec.connection", item.getConnection());
        addStringAttribute(builder, "onec.metadata", item.getMetadata());
        addStringAttribute(builder, "onec.metadata.uuid", item.getMetadataUuid());
        addStringAttribute(builder, "onec.data", item.getData());
        addStringAttribute(builder, "onec.data.presentation", item.getDataPresentation());
        addStringAttribute(builder, "onec.server", item.getServer());
        addIntAttribute(builder, "onec.main.port", item.getMainPort());
        addIntAttribute(builder, "onec.add.port", item.getAddPort());
        addIntAttribute(builder, "onec.session", item.getSession());
        addIntAttribute(builder, "onec.id", item.getId());

        if (item.getTransactionStatus() != null) {
            addStringAttribute(builder, "onec.transaction.status", item.getTransactionStatus().getValue());
        }
        if (item.getTransactionDateTime() != null) {
            addStringAttribute(builder, "onec.transaction.datetime", item.getTransactionDateTime().toString());
        }
        addIntAttribute(builder, "onec.transaction.number", item.getTransactionNumber());

        return builder.build();
    }

    static SeverityNumber mapSeverity(Severity severity) {
        if (severity == null) {
            return SeverityNumber.SEVERITY_NUMBER_UNSPECIFIED;
        }
        return switch (severity) {
            case INFORMATION -> SeverityNumber.SEVERITY_NUMBER_INFO;
            case WARNING -> SeverityNumber.SEVERITY_NUMBER_WARN;
            case ERROR -> SeverityNumber.SEVERITY_NUMBER_ERROR;
            case NOTE -> SeverityNumber.SEVERITY_NUMBER_DEBUG;
        };
    }

    static long toNanos(LocalDateTime dateTime) {
        long epochSecond = dateTime.toEpochSecond(ZoneOffset.UTC);
        return epochSecond * 1_000_000_000L + dateTime.getNano();
    }

    private static void addStringAttribute(LogRecord.Builder builder, String key, String value) {
        if (value != null) {
            builder.addAttributes(stringKeyValue(key, value));
        }
    }

    private static void addIntAttribute(LogRecord.Builder builder, String key, long value) {
        builder.addAttributes(KeyValue.newBuilder()
                .setKey(key)
                .setValue(AnyValue.newBuilder().setIntValue(value).build())
                .build());
    }

    private static KeyValue stringKeyValue(String key, String value) {
        return KeyValue.newBuilder()
                .setKey(key)
                .setValue(AnyValue.newBuilder().setStringValue(value).build())
                .build();
    }
}
