package com.onec.log.exporter.loki;

import com.google.protobuf.Timestamp;
import com.onec.log.exporter.loki.proto.Logproto;
import com.onec.log.model.EventLogItem;
import tools.jackson.databind.json.JsonMapper;
import com.onec.log.core.util.ObjectMapperFactory;
import org.xerial.snappy.Snappy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/**
 * Builds Loki Push API protobuf payloads from EventLogItem batches.
 *
 * <p>Produces {@code PushRequest} messages compatible with Loki's
 * {@code application/x-protobuf} content type. Items are grouped by
 * severity and application labels, sorted by timestamp within each stream.
 *
 * <p>Snappy block compression is applied via {@link #buildCompressedProtobufPayload}.
 */
public final class LokiProtoPayloadBuilder {

    private static final JsonMapper OBJECT_MAPPER = ObjectMapperFactory.createDefault();

    private LokiProtoPayloadBuilder() {
    }

    /**
     * Builds a serialized PushRequest protobuf payload.
     *
     * @param items the event log items; must not be null
     * @param databaseName the database name for labels; may be null
     * @return serialized protobuf bytes
     */
    public static byte[] buildProtobufPayload(List<EventLogItem> items, String databaseName) {
        return buildProtobufPayload(items, databaseName, null);
    }

    public static byte[] buildProtobufPayload(List<EventLogItem> items, String databaseName,
                                              String storageQualifier) {
        return buildProtobufPayload(items, databaseName, storageQualifier, 0);
    }

    public static byte[] buildProtobufPayload(List<EventLogItem> items, String databaseName,
                                              String storageQualifier, int maxLineBytes) {
        Objects.requireNonNull(items, "items must not be null");

        var sanitizedDb = LokiPayloadUtils.nullOrEmptyToUnknown(databaseName);
        var requestBuilder = Logproto.PushRequest.newBuilder();

        if (!items.isEmpty()) {
            var grouped = LokiPayloadUtils.groupAndSort(items);
            var lineBuf = new ByteArrayOutputStream(512);

            for (var entry : grouped.entrySet()) {
                var groupItems = entry.getValue();
                var first = groupItems.getFirst();

                String labels = formatLabels(sanitizedDb, first, storageQualifier);

                var streamBuilder = Logproto.StreamAdapter.newBuilder()
                        .setLabels(labels);

                for (var item : groupItems) {
                    streamBuilder.addEntries(buildEntry(item, lineBuf, maxLineBytes));
                }

                requestBuilder.addStreams(streamBuilder.build());
            }
        }

        return requestBuilder.build().toByteArray();
    }

    /**
     * Builds a Snappy-compressed protobuf payload.
     *
     * @param items the event log items; must not be null
     * @param databaseName the database name for labels; may be null
     * @return Snappy-compressed protobuf bytes
     */
    public static byte[] buildCompressedProtobufPayload(List<EventLogItem> items, String databaseName) {
        return buildCompressedProtobufPayload(items, databaseName, null, 0);
    }

    public static byte[] buildCompressedProtobufPayload(List<EventLogItem> items, String databaseName,
                                                        String storageQualifier) {
        return buildCompressedProtobufPayload(items, databaseName, storageQualifier, 0);
    }

    public static byte[] buildCompressedProtobufPayload(List<EventLogItem> items, String databaseName,
                                                        String storageQualifier, int maxLineBytes) {
        Objects.requireNonNull(items, "items must not be null");

        byte[] payload = buildProtobufPayload(items, databaseName, storageQualifier, maxLineBytes);
        try {
            return Snappy.compress(payload);
        } catch (IOException e) {
            throw new LokiStorageException("Failed to compress protobuf payload with Snappy", e);
        }
    }

    private static Logproto.EntryAdapter buildEntry(EventLogItem item, ByteArrayOutputStream lineBuf,
                                                    int maxLineBytes) {
        var entryBuilder = Logproto.EntryAdapter.newBuilder();

        // EventLogItem.dateTime is @NotNull (set by the converter), so no null guard is needed.
        long epochSecond = item.getDateTime().toEpochSecond(ZoneOffset.UTC);
        int nanos = item.getDateTime().getNano();
        entryBuilder.setTimestamp(Timestamp.newBuilder()
                .setSeconds(epochSecond)
                .setNanos(nanos)
                .build());

        entryBuilder.setLine(buildLogLine(item, lineBuf, maxLineBytes));
        addStructuredMetadata(entryBuilder, item);

        return entryBuilder.build();
    }

    static String buildLogLine(EventLogItem item) {
        return buildLogLine(item, new ByteArrayOutputStream(256), 0);
    }

    static String buildLogLine(EventLogItem item, ByteArrayOutputStream lineBuf, int maxLineBytes) {
        LokiPayloadUtils.serializeLogLine(OBJECT_MAPPER, item, lineBuf, maxLineBytes);
        return lineBuf.toString(StandardCharsets.UTF_8);
    }

    private static void addStructuredMetadata(Logproto.EntryAdapter.Builder entryBuilder, EventLogItem item) {
        addLabelPairIfNotNull(entryBuilder, "event", item.getEvent());
        addLabelPairIfNotNull(entryBuilder, "user", item.getUser());
        addLabelPairIfNotNull(entryBuilder, "userUuid", item.getUserUuid());
        addLabelPairIfNotNull(entryBuilder, "computer", item.getComputer());
        addLabelPairIfNotNull(entryBuilder, "server", item.getServer());
        addLabelPairIfNotNull(entryBuilder, "metadata", item.getMetadata());
        addLabelPairIfNotNull(entryBuilder, "metadataUuid", item.getMetadataUuid());
        addLabelPair(entryBuilder, "session", String.valueOf(item.getSession()));
        addLabelPair(entryBuilder, "connection", String.valueOf(item.getConnection()));
        addLabelPair(entryBuilder, "transactionStatus", item.getTransactionStatus().getValue());
    }

    private static void addLabelPairIfNotNull(Logproto.EntryAdapter.Builder builder, String name, String value) {
        if (value != null) {
            addLabelPair(builder, name, value);
        }
    }

    private static void addLabelPair(Logproto.EntryAdapter.Builder builder, String name, String value) {
        builder.addStructuredMetadata(Logproto.LabelPairAdapter.newBuilder()
                .setName(name)
                .setValue(value)
                .build());
    }

    static String formatLabels(String database, EventLogItem item, String storageQualifier) {
        String instanceLabel = (storageQualifier != null && !storageQualifier.isBlank())
                ? "instance=\"" + escapeLabelValue(storageQualifier) + "\", "
                : "";
        return "{job=\"" + LokiPayloadUtils.JOB_LABEL_VALUE + "\", " +
                "database=\"" + escapeLabelValue(database) + "\", " +
                instanceLabel +
                "severity=\"" + item.getSeverity().getValue() + "\", " +
                "application=\"" + escapeLabelValue(LokiPayloadUtils.nullOrEmptyToUnknown(item.getApplication())) + "\"}";
    }

    private static String escapeLabelValue(String value) {
        if (value.indexOf('\\') < 0 && value.indexOf('"') < 0 && value.indexOf('\n') < 0) {
            return value;
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}
