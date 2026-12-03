package com.onec.log.exporter.util;

import com.onec.log.exporter.util.IndexGroupingUtils.GroupingResult;
import com.onec.log.exporter.util.IndexGroupingUtils.IndexBatch;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Covers the degraded-element contract of {@link IndexGroupingUtils} (issue #32).
 *
 * <p>Before this, line "entity.getDateTime().format(...)" was unguarded and a single bad element threw a
 * raw {@link NullPointerException} out of the grouping call. That exception was not in the closed list
 * of types {@code FallbackEventLogWriter} then spilled (the list is gone since issue #109), so the whole
 * batch was counted lost and never spilled — the most expensive possible outcome for one malformed
 * event.
 *
 * <p>Note on reachability: the internal pipeline cannot produce these inputs (the queue rejects nulls,
 * {@code EventLogItem.dateTime} is Lombok-non-null, callers pass {@code List.copyOf}). They are
 * reachable through the public {@code EventLogWriter} SPI, whose {@code @NotNull} applies to the list
 * and not to its elements, so the triggers here are constructed directly.
 */
class IndexGroupingUtilsTest {

    private static final String BASE = "eventlog";

    @Test
    void validItemsGroupByDayUnchanged() {
        List<EventLogItem> items = List.of(
                item(1, "2024-03-01T10:00:00"),
                item(2, "2024-03-01T23:59:59"),
                item(3, "2024-03-02T00:00:00"));

        GroupingResult result = IndexGroupingUtils.group(items, BASE, "D");

        assertEquals(0, result.nullItems());
        assertEquals(0, result.nullDateTimes());
        assertEquals(List.of(BASE + "-20240301", BASE + "-20240302"),
                result.batches().stream().map(IndexBatch::indexName).toList());
        assertEquals(2, result.batches().get(0).entities().size());
    }

    @Test
    void itemWithNullDateTimeGoesToUnknownIndexAndIsCounted() {
        EventLogItem broken = mock(EventLogItem.class); // getDateTime() returns null
        List<EventLogItem> items = List.of(item(1, "2024-03-01T10:00:00"), broken);

        GroupingResult result = IndexGroupingUtils.group(items, BASE, "D");

        assertEquals(1, result.nullDateTimes());
        assertEquals(0, result.nullItems(), "a routed item is not a dropped item");

        IndexBatch unknown = result.batches().stream()
                .filter(b -> b.indexName().equals(BASE + "-unknown"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("expected an -unknown batch"));
        assertEquals(List.of(broken), unknown.entities());

        // The healthy item is untouched — one bad element must not disturb the rest of the batch.
        assertTrue(result.batches().stream()
                .anyMatch(b -> b.indexName().equals(BASE + "-20240301")));
    }

    @Test
    void unknownIndexIsCoveredByTheIndexTemplateGlob() {
        // The storages register their template against eventLogItemsIndex + "-*", so the fallback index
        // must match that glob or its documents would land with dynamic mapping instead.
        EventLogItem broken = mock(EventLogItem.class);
        GroupingResult result = IndexGroupingUtils.group(List.of(broken), BASE, "D");

        String indexName = result.batches().get(0).indexName();
        assertTrue(indexName.startsWith(BASE + "-"), "must match the '" + BASE + "-*' template glob");
        assertEquals(BASE + "-unknown", indexName);
    }

    @Test
    void nullElementIsDroppedAndCountedWhenSeparating() {
        List<EventLogItem> items = Arrays.asList(item(1, "2024-03-01T10:00:00"), null);

        GroupingResult result = IndexGroupingUtils.group(items, BASE, "D");

        assertEquals(1, result.nullItems());
        assertEquals(0, result.nullDateTimes());
        // Dropped, not routed: a null element has no fields, so routing it to -unknown would only move
        // the NPE into the storage's payload builder.
        assertEquals(1, result.batches().size());
        assertEquals(1, result.batches().get(0).entities().size());
    }

    @Test
    void nullElementIsDroppedInTheNoSeparationBranchToo() {
        List<EventLogItem> items = Arrays.asList(item(1, "2024-03-01T10:00:00"), null, item(2, "2024-03-02T10:00:00"));

        GroupingResult result = IndexGroupingUtils.group(items, BASE, null);

        assertEquals(1, result.nullItems());
        assertEquals(1, result.batches().size());
        assertEquals(BASE + "-all", result.batches().get(0).indexName());
        assertEquals(2, result.batches().get(0).entities().size());
    }

    @Test
    void noSeparationNeverReadsDateTimeSoFallbackStaysZero() {
        // The -all branch does not touch getDateTime() at all, so even a mock with a null timestamp
        // must not be counted as a fallback.
        List<EventLogItem> items = List.of(item(1, "2024-03-01T10:00:00"), mock(EventLogItem.class));

        GroupingResult result = IndexGroupingUtils.group(items, BASE, null);

        assertEquals(0, result.nullDateTimes());
        assertEquals(0, result.nullItems());
        assertEquals(BASE + "-all", result.batches().get(0).indexName());
    }

    @Test
    void cleanNoSeparationBatchReusesTheInputList() {
        // The common configuration must not pay an extra copy for the null scan.
        List<EventLogItem> items = List.of(item(1, "2024-03-01T10:00:00"));

        GroupingResult result = IndexGroupingUtils.group(items, BASE, "none");

        assertSame(items, result.batches().get(0).entities());
    }

    @Test
    void allElementsNullYieldsNoBatches() {
        List<EventLogItem> items = Arrays.asList(null, null);

        GroupingResult result = IndexGroupingUtils.group(items, BASE, "D");

        assertEquals(2, result.nullItems());
        assertTrue(result.batches().isEmpty(), "callers already no-op on an empty batch list");
    }

    @Test
    void emptyInputYieldsEmptyResult() {
        GroupingResult result = IndexGroupingUtils.group(new ArrayList<>(), BASE, "D");

        assertTrue(result.batches().isEmpty());
        assertEquals(0, result.nullItems());
        assertEquals(0, result.nullDateTimes());
    }

    private static EventLogItem item(long id, String dateTime) {
        return TestDataGenerator.builder()
                .id(id)
                .fileName("00000001.lgp")
                .endPosition(id)
                .lgfEndPosition(id)
                .dateTime(LocalDateTime.parse(dateTime))
                .build();
    }
}
