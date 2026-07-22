package com.onec.log.exporter.victorialogs;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.json.JsonMapper;
import com.onec.log.core.util.ObjectMapperFactory;
import com.onec.log.model.EventLogItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.zip.GZIPOutputStream;

/**
 * Builds JSON Lines (NDJSON) payloads for VictoriaLogs {@code /insert/jsonline} endpoint.
 *
 * <p>Each {@link EventLogItem} is serialized as a single JSON line with all fields.
 * The resulting payload is a sequence of JSON objects separated by newlines.
 */
public final class VictoriaLogsPayloadBuilder {

    private static final Logger log = LoggerFactory.getLogger(VictoriaLogsPayloadBuilder.class);
    private static final JsonMapper OBJECT_MAPPER = ObjectMapperFactory.createDefault();
    private static final String UNKNOWN = "unknown";

    private VictoriaLogsPayloadBuilder() {
    }

    /**
     * Builds a JSON Lines payload from a list of event log items.
     *
     * @param items        the items to serialize; must not be null
     * @param databaseName the database name to include in each line
     * @return byte array containing NDJSON payload
     */
    public static byte[] buildPayload(List<EventLogItem> items, String databaseName) {
        return buildPayload(items, databaseName, null);
    }

    public static byte[] buildPayload(List<EventLogItem> items, String databaseName,
                                      String storageQualifier) {
        Objects.requireNonNull(items, "items must not be null");

        if (items.isEmpty()) {
            return new byte[0];
        }

        var sanitizedDb = nullOrEmptyToUnknown(databaseName);
        var baos = new ByteArrayOutputStream(items.size() * 256);

        try (var gen = OBJECT_MAPPER.createGenerator(baos)) {
            for (var item : items) {
                writeJsonLine(gen, item, sanitizedDb, storageQualifier);
                gen.writeRaw('\n');
            }
        } catch (JacksonException e) {
            throw new VictoriaLogsStorageException("Failed to build VictoriaLogs payload", e);
        }

        return baos.toByteArray();
    }

    /**
     * Compresses data with GZIP.
     *
     * @param data the data to compress; must not be null
     * @return GZIP-compressed data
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
            throw new VictoriaLogsStorageException("Failed to compress payload with GZIP", e);
        }
    }

    private static void writeJsonLine(JsonGenerator gen, EventLogItem item, String databaseName,
                                      String storageQualifier) {
        gen.writeStartObject();

        gen.writeStringProperty("_time", formatTimestamp(item.getDateTime()));
        gen.writeStringProperty("_msg", buildMessage(item));

        gen.writeStringProperty("database", databaseName);
        if (storageQualifier != null && !storageQualifier.isBlank()) {
            // Stream-isolating field; mirrored into _stream_fields so VictoriaLogs keys streams on it.
            gen.writeStringProperty("instance", storageQualifier);
        }
        gen.writeStringProperty("severity", item.getSeverity() != null ? item.getSeverity().getValue() : UNKNOWN);
        gen.writeStringProperty("application", nullOrEmptyToUnknown(item.getApplication()));

        gen.writeNumberProperty("id", item.getId());
        writeIfNotNull(gen, "event", item.getEvent());
        writeIfNotNull(gen, "user", item.getUser());
        writeIfNotNull(gen, "userUuid", item.getUserUuid());
        writeIfNotNull(gen, "computer", item.getComputer());
        writeIfNotNull(gen, "server", item.getServer());
        writeIfNotNull(gen, "metadata", item.getMetadata());
        writeIfNotNull(gen, "metadataUuid", item.getMetadataUuid());
        writeIfNotNull(gen, "comment", item.getComment());
        writeIfNotNull(gen, "data", item.getData());
        writeIfNotNull(gen, "dataPresentation", item.getDataPresentation());

        gen.writeNumberProperty("session", item.getSession());
        gen.writeNumberProperty("connection", item.getConnection());
        gen.writeNumberProperty("mainPort", item.getMainPort());
        gen.writeNumberProperty("addPort", item.getAddPort());

        gen.writeNumberProperty("transactionNumber", item.getTransactionNumber());
        if (item.getTransactionStatus() != null) {
            gen.writeStringProperty("transactionStatus", item.getTransactionStatus().getValue());
        }
        if (item.getTransactionDateTime() != null) {
            gen.writeStringProperty("transactionDateTime", item.getTransactionDateTime().toString());
        }

        gen.writeEndObject();
    }

    private static String buildMessage(EventLogItem item) {
        if (item.getComment() != null && !item.getComment().isEmpty()) {
            return item.getComment();
        }
        if (item.getDataPresentation() != null && !item.getDataPresentation().isEmpty()) {
            return item.getDataPresentation();
        }
        if (item.getData() != null && !item.getData().isEmpty()) {
            return item.getData();
        }
        return "";
    }

    // Millisecond precision is sufficient for 1C:Enterprise event logs (minimum granularity is 1 second)
    static String formatTimestamp(LocalDateTime dt) {
        if (dt == null) {
            log.warn("EventLogItem has null dateTime, using '0' (server-side timestamp) for VictoriaLogs export");
            return "0";
        }
        var sb = new StringBuilder(29);
        appendPadded(sb, dt.getYear(), 4);
        sb.append('-');
        appendPadded(sb, dt.getMonthValue(), 2);
        sb.append('-');
        appendPadded(sb, dt.getDayOfMonth(), 2);
        sb.append('T');
        appendPadded(sb, dt.getHour(), 2);
        sb.append(':');
        appendPadded(sb, dt.getMinute(), 2);
        sb.append(':');
        appendPadded(sb, dt.getSecond(), 2);
        int ms = dt.getNano() / 1_000_000;
        if (ms != 0) {
            sb.append('.');
            appendPadded(sb, ms, 3);
        }
        sb.append('Z');
        return sb.toString();
    }

    private static void appendPadded(StringBuilder sb, int value, int width) {
        String s = Integer.toString(value);
        for (int i = s.length(); i < width; i++) {
            sb.append('0');
        }
        sb.append(s);
    }

    private static void writeIfNotNull(JsonGenerator gen, String fieldName, String value) {
        if (value != null) {
            gen.writeStringProperty(fieldName, value);
        }
    }

    private static String nullOrEmptyToUnknown(String value) {
        return (value == null || value.isEmpty()) ? UNKNOWN : value;
    }
}
