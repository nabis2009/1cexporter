package com.onec.log.exporter.loki;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.json.JsonMapper;
import com.onec.log.model.EventLogItem;
import com.onec.log.core.util.ObjectMapperFactory;
import org.xerial.snappy.Snappy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.zip.GZIPOutputStream;

public final class LokiPayloadBuilder {

    private static final JsonMapper OBJECT_MAPPER = ObjectMapperFactory.createDefault();

    private LokiPayloadBuilder() {
    }

    public static byte[] buildPushPayload(List<EventLogItem> items, String databaseName) {
        return buildPushPayload(items, databaseName, null);
    }

    public static byte[] buildPushPayload(List<EventLogItem> items, String databaseName,
                                          String storageQualifier) {
        Objects.requireNonNull(items, "items must not be null");

        var sanitizedDb = LokiPayloadUtils.nullOrEmptyToUnknown(databaseName);
        var baos = new ByteArrayOutputStream(Math.max(64, items.size() * 512));

        try (var gen = OBJECT_MAPPER.createGenerator(baos)) {
            writeStreams(gen, items, sanitizedDb, storageQualifier);
        } catch (JacksonException e) {
            throw new LokiStorageException("Failed to serialize Loki push payload", e);
        }

        return baos.toByteArray();
    }

    public static byte[] buildCompressedPushPayload(List<EventLogItem> items, String databaseName,
                                                    CompressionType compressionType) {
        return buildCompressedPushPayload(items, databaseName, null, compressionType);
    }

    public static byte[] buildCompressedPushPayload(List<EventLogItem> items, String databaseName,
                                                    String storageQualifier,
                                                    CompressionType compressionType) {
        Objects.requireNonNull(items, "items must not be null");
        Objects.requireNonNull(compressionType, "compressionType must not be null");

        return switch (compressionType) {
            case NONE -> buildPushPayload(items, databaseName, storageQualifier);
            case SNAPPY -> compressSnappy(buildPushPayload(items, databaseName, storageQualifier));
            case GZIP -> buildGzipCompressedPayload(items, databaseName, storageQualifier);
        };
    }

    private static byte[] buildGzipCompressedPayload(List<EventLogItem> items, String databaseName,
                                                     String storageQualifier) {
        var sanitizedDb = LokiPayloadUtils.nullOrEmptyToUnknown(databaseName);
        var baos = new ByteArrayOutputStream(Math.max(64, items.size() * 256));

        try {
            var gzipStream = new GZIPOutputStream(baos);
            try (gzipStream; var gen = OBJECT_MAPPER.createGenerator(gzipStream)) {
                writeStreams(gen, items, sanitizedDb, storageQualifier);
            }
        } catch (IOException e) {
            throw new LokiStorageException("Failed to serialize and compress Loki push payload", e);
        }

        return baos.toByteArray();
    }

    static byte[] compressSnappy(byte[] data) {
        Objects.requireNonNull(data, "data must not be null");
        try {
            return Snappy.compress(data);
        } catch (IOException e) {
            throw new LokiStorageException("Failed to compress payload with Snappy", e);
        }
    }

    public static byte[] compressGzip(byte[] data) {
        Objects.requireNonNull(data, "data must not be null");
        try {
            var buffer = new ByteArrayOutputStream(Math.max(32, data.length / 4));
            try (var gzip = new GZIPOutputStream(buffer)) {
                gzip.write(data);
            }
            return buffer.toByteArray();
        } catch (IOException e) {
            throw new LokiStorageException("Failed to compress payload with GZIP", e);
        }
    }

    private static void writeStreams(JsonGenerator gen, List<EventLogItem> items,
                                     String sanitizedDb, String storageQualifier) {
        boolean hasQualifier = storageQualifier != null && !storageQualifier.isBlank();
        gen.writeStartObject();
        gen.writeArrayPropertyStart("streams");

        if (!items.isEmpty()) {
            var grouped = LokiPayloadUtils.groupAndSort(items);
            var logLineBuf = new ByteArrayOutputStream(512);

            for (var entry : grouped.entrySet()) {
                var groupItems = entry.getValue();
                var first = groupItems.getFirst();

                gen.writeStartObject();

                gen.writeObjectPropertyStart("stream");
                gen.writeStringProperty("job", LokiPayloadUtils.JOB_LABEL_VALUE);
                gen.writeStringProperty("database", sanitizedDb);
                if (hasQualifier) {
                    // Distinguishes several info bases that share a database name on the same Loki backend.
                    gen.writeStringProperty("instance", storageQualifier);
                }
                gen.writeStringProperty("severity", first.getSeverity().getValue());
                gen.writeStringProperty("application", LokiPayloadUtils.nullOrEmptyToUnknown(first.getApplication()));
                gen.writeEndObject();

                gen.writeArrayPropertyStart("values");

                for (var item : groupItems) {
                    gen.writeStartArray();
                    gen.writeString(toTimestampNanos(item.getDateTime()));
                    writeLogLineAsString(gen, item, logLineBuf);
                    writeStructuredMetadata(gen, item);
                    gen.writeEndArray();
                }

                gen.writeEndArray();
                gen.writeEndObject();
            }
        }

        gen.writeEndArray();
        gen.writeEndObject();
    }

    private static void writeLogLineAsString(JsonGenerator gen, EventLogItem item,
                                              ByteArrayOutputStream buf) {
        buf.reset();
        try (var inner = OBJECT_MAPPER.createGenerator(buf)) {
            inner.writeStartObject();
            inner.writeNumberProperty("id", item.getId());
            writeIfNotNull(inner, "comment", item.getComment());
            writeIfNotNull(inner, "data", item.getData());
            writeIfNotNull(inner, "dataPresentation", item.getDataPresentation());
            inner.writeNumberProperty("transactionNumber", item.getTransactionNumber());
            if (item.getTransactionDateTime() != null) {
                inner.writeStringProperty("transactionDateTime", item.getTransactionDateTime().toString());
            } else {
                inner.writeNullProperty("transactionDateTime");
            }
            inner.writeNumberProperty("mainPort", item.getMainPort());
            inner.writeNumberProperty("addPort", item.getAddPort());
            inner.writeEndObject();
        }
        gen.writeString(buf.toString(StandardCharsets.UTF_8));
    }

    private static void writeStructuredMetadata(JsonGenerator gen, EventLogItem item) {
        gen.writeStartObject();
        writeIfNotNull(gen, "event", item.getEvent());
        writeIfNotNull(gen, "user", item.getUser());
        writeIfNotNull(gen, "userUuid", item.getUserUuid());
        writeIfNotNull(gen, "computer", item.getComputer());
        writeIfNotNull(gen, "server", item.getServer());
        writeIfNotNull(gen, "metadata", item.getMetadata());
        writeIfNotNull(gen, "metadataUuid", item.getMetadataUuid());
        gen.writeStringProperty("session", String.valueOf(item.getSession()));
        gen.writeStringProperty("connection", String.valueOf(item.getConnection()));
        gen.writeStringProperty("transactionStatus", item.getTransactionStatus().getValue());
        gen.writeEndObject();
    }

    private static void writeIfNotNull(JsonGenerator gen, String fieldName, String value) {
        if (value != null) {
            gen.writeStringProperty(fieldName, value);
        }
    }

    private static String toTimestampNanos(LocalDateTime dateTime) {
        long epochSecond = dateTime.toEpochSecond(ZoneOffset.UTC);
        return String.valueOf(epochSecond * 1_000_000_000L + dateTime.getNano());
    }
}
