package com.onec.log.exporter.loki;

import com.onec.log.model.EventLogItem;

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
}
