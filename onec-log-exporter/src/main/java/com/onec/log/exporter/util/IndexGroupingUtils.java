package com.onec.log.exporter.util;

import com.onec.log.model.EventLogItem;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class IndexGroupingUtils {

    private static final DateTimeFormatter FMT_HOUR = DateTimeFormatter.ofPattern("yyyyMMddHH");
    private static final DateTimeFormatter FMT_DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter FMT_MONTH = DateTimeFormatter.ofPattern("yyyyMM");

    private IndexGroupingUtils() {}

    public record IndexBatch(@NotNull String indexName, @NotNull List<EventLogItem> entities) {}

    public static @NotNull List<IndexBatch> groupByDateTimeSeparation(@NotNull List<EventLogItem> entities,
                                                                      @NotNull String baseIndex,
                                                                      @Nullable String separation) {
        if (entities.isEmpty()) {
            return List.of();
        }

        DateTimeFormatter formatter = separation == null ? null : switch (separation) {
            case "H" -> FMT_HOUR;
            case "D" -> FMT_DAY;
            case "M" -> FMT_MONTH;
            default -> null;
        };

        if (formatter == null) {
            return List.of(new IndexBatch(baseIndex + "-all", entities));
        }

        Map<String, List<EventLogItem>> groups = new TreeMap<>();
        for (EventLogItem entity : entities) {
            String key = entity.getDateTime().format(formatter);
            groups.computeIfAbsent(key, _ -> new ArrayList<>()).add(entity);
        }

        List<IndexBatch> result = new ArrayList<>(groups.size());
        for (Map.Entry<String, List<EventLogItem>> entry : groups.entrySet()) {
            result.add(new IndexBatch(baseIndex + "-" + entry.getKey(), entry.getValue()));
        }
        return result;
    }
}
