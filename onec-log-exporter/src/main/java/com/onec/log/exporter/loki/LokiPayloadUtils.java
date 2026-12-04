package com.onec.log.exporter.loki;

import com.onec.log.model.EventLogItem;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared utilities for Loki payload builders (JSON and Protobuf).
 */
final class LokiPayloadUtils {

    static final String UNKNOWN = "unknown";
    static final String JOB_LABEL_VALUE = "1c-eventlog";
    static final String TRUNCATED_SUFFIX = "... [truncated]";
    private static final int FIXED_ITEM_OVERHEAD_BYTES = 512;

    // Bounded by domain: severity (~5 values) × application (~10 values in 1C) = ~50 entries max
    private static final ConcurrentHashMap<String, ConcurrentHashMap<String, String>> LABEL_KEY_CACHE =
            new ConcurrentHashMap<>(8);

    private LokiPayloadUtils() {
    }

    static String nullOrEmptyToUnknown(String value) {
        return (value == null || value.isEmpty()) ? UNKNOWN : value;
    }

    static String labelSetKey(EventLogItem item) {
        var sev = item.getSeverity().getValue();
        var app = nullOrEmptyToUnknown(item.getApplication());
        return LABEL_KEY_CACHE
                .computeIfAbsent(sev, _ -> new ConcurrentHashMap<>(4))
                .computeIfAbsent(app, a -> sev + "|" + a);
    }

    static Map<String, List<EventLogItem>> groupAndSort(List<EventLogItem> items) {
        record KeyedItem(String key, EventLogItem item) {}

        var keyed = new ArrayList<KeyedItem>(items.size());
        for (var item : items) {
            keyed.add(new KeyedItem(labelSetKey(item), item));
        }
        keyed.sort(Comparator.comparing(KeyedItem::key)
                .thenComparing(ki -> ki.item().getDateTime()));

        var result = new LinkedHashMap<String, List<EventLogItem>>(16, 0.75f);
        for (var ki : keyed) {
            result.computeIfAbsent(ki.key(), _ -> new ArrayList<>()).add(ki.item());
        }

        return result;
    }

    /**
     * Splits a batch into sequential sub-batches whose estimated uncompressed size does not exceed
     * {@code maxBatchBytes}. Preserves chronological order across chunks so Loki stream timestamps
     * remain monotonic.
     */
    static List<List<EventLogItem>> splitIntoByteBoundedChunks(List<EventLogItem> items,
                                                               int maxBatchBytes,
                                                               int maxLineBytes) {
        if (maxBatchBytes <= 0 || items.size() <= 1) {
            return List.of(items);
        }

        List<List<EventLogItem>> chunks = null;
        int chunkStart = 0;
        long chunkBytes = 0;

        for (int i = 0; i < items.size(); i++) {
            long itemBytes = estimateItemBytes(items.get(i), maxLineBytes);
            if (i > chunkStart && chunkBytes + itemBytes > maxBatchBytes) {
                if (chunks == null) {
                    chunks = new ArrayList<>(4);
                }
                chunks.add(items.subList(chunkStart, i));
                chunkStart = i;
                chunkBytes = itemBytes;
            } else {
                chunkBytes += itemBytes;
            }
        }

        if (chunks == null) {
            return List.of(items);
        }
        chunks.add(items.subList(chunkStart, items.size()));
        return chunks;
    }

    static long estimateItemBytes(EventLogItem item, int maxLineBytes) {
        long lineBytes = 128L
                + utf8UpperBound(item.getComment())
                + utf8UpperBound(item.getData())
                + utf8UpperBound(item.getDataPresentation());
        if (maxLineBytes > 0 && lineBytes > maxLineBytes) {
            lineBytes = maxLineBytes;
        }
        long metadataBytes = utf8UpperBound(item.getEvent())
                + utf8UpperBound(item.getUser())
                + utf8UpperBound(item.getUserUuid())
                + utf8UpperBound(item.getComputer())
                + utf8UpperBound(item.getServer())
                + utf8UpperBound(item.getMetadata())
                + utf8UpperBound(item.getMetadataUuid());
        return FIXED_ITEM_OVERHEAD_BYTES + lineBytes + metadataBytes;
    }

    private static long utf8UpperBound(String value) {
        // Cyrillic characters encode to 2 bytes in UTF-8; multiplying char count by 2 is a fast,
        // allocation-free conservative bound for Russian 1C event log text.
        return value == null ? 0L : value.length() * 2L;
    }

    /**
     * Serializes the Loki log line JSON for {@code item} into {@code buf}, truncating oversized
     * text fields ({@code data}, {@code comment}, {@code dataPresentation}) and marking
     * {@code "truncated": true} when {@code maxLineBytes > 0} and the UTF-8 byte length exceeds
     * {@code maxLineBytes}.
     *
     * @return {@code true} if the line was truncated, {@code false} otherwise
     */
    static boolean serializeLogLine(JsonMapper mapper, EventLogItem item,
                                    ByteArrayOutputStream buf, int maxLineBytes) {
        writeLogLineJson(mapper, item, buf, item.getComment(), item.getData(), item.getDataPresentation(), false);
        if (maxLineBytes <= 0 || buf.size() <= maxLineBytes) {
            return false;
        }

        // Measure minimal skeleton with empty variable fields and "truncated":true
        writeLogLineJson(mapper, item, buf, null, null, null, true);
        int skeletonBytes = buf.size();
        int budget = Math.max(0, maxLineBytes - skeletonBytes - 64);

        String comment = item.getComment();
        String data = item.getData();
        String dataPres = item.getDataPresentation();

        // Distribute available byte budget across present text fields without dropping small ones
        int cBytes = utf8Length(comment);
        int pBytes = utf8Length(dataPres);
        int dBytes = utf8Length(data);

        int[] caps = allocateBudgets(budget, cBytes, pBytes, dBytes);
        comment = truncateUtf8(comment, caps[0]);
        dataPres = truncateUtf8(dataPres, caps[1]);
        data = truncateUtf8(data, caps[2]);

        // JSON escaping (newlines, quotes, backslashes, control chars) can expand bytes beyond raw UTF-8 length;
        // tighten proportionally if needed so the final JSON strictly fits <= maxLineBytes.
        for (int pass = 0; pass < 6; pass++) {
            writeLogLineJson(mapper, item, buf, comment, data, dataPres, true);
            if (buf.size() <= maxLineBytes) {
                return true;
            }
            double ratio = (double) Math.max(1, maxLineBytes - skeletonBytes - 64) / Math.max(1, buf.size() - skeletonBytes);
            double shrink = Math.min(0.85, Math.max(0.25, ratio * 0.9));
            if (data != null && data.length() > TRUNCATED_SUFFIX.length()) {
                data = truncateUtf8(item.getData(), (int) (utf8Length(data) * shrink));
            }
            if (comment != null && comment.length() > TRUNCATED_SUFFIX.length()) {
                comment = truncateUtf8(item.getComment(), (int) (utf8Length(comment) * shrink));
            }
            if (dataPres != null && dataPres.length() > TRUNCATED_SUFFIX.length()) {
                dataPres = truncateUtf8(item.getDataPresentation(), (int) (utf8Length(dataPres) * shrink));
            }
        }

        // Final fallback if maxLineBytes is extremely small
        writeLogLineJson(mapper, item, buf, null, null, null, true);
        return true;
    }

    private static int[] allocateBudgets(int totalBudget, int cBytes, int pBytes, int dBytes) {
        int[] sizes = {cBytes, pBytes, dBytes};
        int[] caps = {cBytes, pBytes, dBytes};
        int remaining = totalBudget;
        boolean[] fixed = {false, false, false};

        for (int round = 0; round < 3; round++) {
            int unfixedCount = 0;
            for (int i = 0; i < 3; i++) {
                if (!fixed[i]) {
                    unfixedCount++;
                }
            }
            if (unfixedCount == 0) {
                break;
            }
            int fairShare = remaining / unfixedCount;
            boolean progressed = false;
            for (int i = 0; i < 3; i++) {
                if (!fixed[i] && sizes[i] <= fairShare) {
                    caps[i] = sizes[i];
                    remaining -= sizes[i];
                    fixed[i] = true;
                    progressed = true;
                }
            }
            if (!progressed) {
                for (int i = 0; i < 3; i++) {
                    if (!fixed[i]) {
                        caps[i] = fairShare;
                    }
                }
                break;
            }
        }
        return caps;
    }

    private static int utf8Length(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String truncateUtf8(String value, int maxBytes) {
        if (value == null) {
            return null;
        }
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        if (utf8.length <= maxBytes) {
            return value;
        }
        byte[] suffixBytes = TRUNCATED_SUFFIX.getBytes(StandardCharsets.UTF_8);
        if (maxBytes <= suffixBytes.length) {
            return "";
        }
        int contentMax = maxBytes - suffixBytes.length;
        int end = contentMax;
        // Walk back to UTF-8 codepoint boundary (continuation bytes match 10xxxxxx)
        while (end > 0 && (utf8[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(utf8, 0, end, StandardCharsets.UTF_8) + TRUNCATED_SUFFIX;
    }

    private static void writeLogLineJson(JsonMapper mapper, EventLogItem item,
                                         ByteArrayOutputStream buf,
                                         String comment, String data, String dataPresentation,
                                         boolean truncated) {
        buf.reset();
        try (var inner = mapper.createGenerator(buf)) {
            inner.writeStartObject();
            inner.writeNumberProperty("id", item.getId());
            if (comment != null) {
                inner.writeStringProperty("comment", comment);
            }
            if (data != null) {
                inner.writeStringProperty("data", data);
            }
            if (dataPresentation != null) {
                inner.writeStringProperty("dataPresentation", dataPresentation);
            }
            inner.writeNumberProperty("transactionNumber", item.getTransactionNumber());
            if (item.getTransactionDateTime() != null) {
                inner.writeStringProperty("transactionDateTime", item.getTransactionDateTime().toString());
            } else {
                inner.writeNullProperty("transactionDateTime");
            }
            inner.writeNumberProperty("mainPort", item.getMainPort());
            inner.writeNumberProperty("addPort", item.getAddPort());
            if (truncated) {
                inner.writeBooleanProperty("truncated", true);
            }
            inner.writeEndObject();
        } catch (JacksonException e) {
            throw new LokiStorageException("Failed to build log line JSON", e);
        }
    }
}
