package com.onec.log.exporter.util;

import com.onec.log.model.EventLogItem;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.DateTimeException;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Groups a batch of events into per-index sub-batches according to the configured date separation.
 *
 * <p>Internal to the exporter: the signature of {@link #group} is not a compatibility surface and may
 * change in a patch release.
 */
@ApiStatus.Internal
public final class IndexGroupingUtils {

    private static final DateTimeFormatter FMT_HOUR = DateTimeFormatter.ofPattern("yyyyMMddHH");
    private static final DateTimeFormatter FMT_DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter FMT_MONTH = DateTimeFormatter.ofPattern("yyyyMM");

    /**
     * Index key for events whose {@code dateTime} could not be read. Cannot collide with a real date
     * key (those are digits only) nor with the {@code -all} bucket of the no-separation branch.
     */
    private static final String UNKNOWN_KEY = "unknown";

    private IndexGroupingUtils() {}

    public record IndexBatch(@NotNull String indexName, @NotNull List<EventLogItem> entities) {}

    /**
     * Result of {@link #group}: the per-index batches plus the degraded-routing counts the caller is
     * expected to surface.
     *
     * <p>The counts are kept separate because they are different classes of problem: a null
     * {@code dateTime} still gets delivered (to the {@code -unknown} index), a null element cannot be
     * — it has no fields to serialize — and is dropped.
     *
     * @param batches        per-index sub-batches; never null, possibly empty
     * @param nullItems      elements that were {@code null} and had to be dropped
     * @param nullDateTimes  elements routed to the {@code -unknown} index
     */
    public record GroupingResult(@NotNull List<IndexBatch> batches, int nullItems, int nullDateTimes) {}

    /**
     * Groups {@code entities} by the date separation, tolerating malformed elements instead of throwing.
     *
     * <p>A null element, a null {@code dateTime} or a formatter failure used to raise a raw
     * {@link NullPointerException} out of this method. {@code FallbackEventLogWriter} did not spill it
     * then, so a single bad element cost the whole batch — counted lost. Since issue #109 it would be
     * spilled instead, and as a hopeless batch it would hold the cursor until quarantined (ADR-0008)
     * — taking the good elements of the batch with it. Elements are therefore degraded individually
     * and reported through {@link GroupingResult}.
     *
     * @param entities   events to group; must not be null, individual elements may be
     * @param baseIndex  index name prefix
     * @param separation {@code "H"}, {@code "D"}, {@code "M"}, or null/unrecognised for no separation
     */
    public static @NotNull GroupingResult group(@NotNull List<EventLogItem> entities,
                                                @NotNull String baseIndex,
                                                @Nullable String separation) {
        if (entities.isEmpty()) {
            return new GroupingResult(List.of(), 0, 0);
        }

        DateTimeFormatter formatter = separation == null ? null : switch (separation) {
            case "H" -> FMT_HOUR;
            case "D" -> FMT_DAY;
            case "M" -> FMT_MONTH;
            default -> null;
        };

        if (formatter == null) {
            return groupWithoutSeparation(entities, baseIndex);
        }

        Map<String, List<EventLogItem>> groups = new TreeMap<>();
        int nullItems = 0;
        int nullDateTimes = 0;

        for (EventLogItem entity : entities) {
            if (entity == null) {
                nullItems++;
                continue;
            }
            String key = formatKey(entity, formatter);
            if (key == null) {
                key = UNKNOWN_KEY;
                nullDateTimes++;
            }
            groups.computeIfAbsent(key, _ -> new ArrayList<>()).add(entity);
        }

        List<IndexBatch> result = new ArrayList<>(groups.size());
        for (Map.Entry<String, List<EventLogItem>> entry : groups.entrySet()) {
            result.add(new IndexBatch(baseIndex + "-" + entry.getKey(), entry.getValue()));
        }
        return new GroupingResult(result, nullItems, nullDateTimes);
    }

    /**
     * The {@code -all} bucket. {@code dateTime} is never read here, so {@code nullDateTimes} is always
     * zero — but null elements still have to go, or they detonate later in the storage's payload
     * builder. Scanning costs one pass; the original list is returned unwrapped when it is clean, so
     * the common case allocates nothing beyond the single batch.
     */
    private static GroupingResult groupWithoutSeparation(List<EventLogItem> entities, String baseIndex) {
        int nullItems = 0;
        for (EventLogItem entity : entities) {
            if (entity == null) {
                nullItems++;
            }
        }

        if (nullItems == 0) {
            return new GroupingResult(List.of(new IndexBatch(baseIndex + "-all", entities)), 0, 0);
        }

        List<EventLogItem> cleaned = new ArrayList<>(entities.size() - nullItems);
        for (EventLogItem entity : entities) {
            if (entity != null) {
                cleaned.add(entity);
            }
        }
        if (cleaned.isEmpty()) {
            return new GroupingResult(List.of(), nullItems, 0);
        }
        return new GroupingResult(List.of(new IndexBatch(baseIndex + "-all", cleaned)), nullItems, 0);
    }

    /**
     * Formats the entity's timestamp, or returns null when it cannot be read. Wraps the {@code format}
     * call rather than only null-checking the field: a defective {@code Temporal} is the same class of
     * problem and must not escape as an exception either.
     */
    private static @Nullable String formatKey(EventLogItem entity, DateTimeFormatter formatter) {
        try {
            var dateTime = entity.getDateTime();
            return dateTime == null ? null : dateTime.format(formatter);
        } catch (DateTimeException _) {
            return null;
        }
    }
}
