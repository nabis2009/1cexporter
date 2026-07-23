package com.onec.log.exporter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.composite.CompositeEventLogWriter;
import com.onec.log.exporter.spill.FallbackEventLogWriter;

import java.util.Locale;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Resolves a human-readable destination name from an {@link EventLogWriter} instance.
 *
 * <p>Used for metrics tagging, logging, and spill directory naming.
 */
public final class StorageDestinationResolver {

    private StorageDestinationResolver() {
    }

    /**
     * Resolves a destination name from an {@link EventLogWriter} instance.
     *
     * <p>If the writer is a {@link FallbackEventLogWriter}, resolves from the primary writer.
     * Strips CGLIB/Spring proxy suffixes and removes "storage" and "eventlogwriter" from the name.
     * For example, {@code ClickHouseStorage$$SpringCGLIB$$0} becomes {@code clickhouse}.
     *
     * @param writer the writer instance
     * @return lowercase destination name
     */
    // removal: instanceof branch kept coherent with the still-present (deprecated for removal in 3.0)
    // CompositeEventLogWriter until it is deleted in the 3.0 sweep. Annotations attach only to
    // declarations, so method scope is the narrowest available here.
    @SuppressWarnings("removal")
    public static String resolve(EventLogWriter writer) {
        Objects.requireNonNull(writer, "writer must not be null");
        if (writer instanceof CompositeEventLogWriter composite) {
            return composite.getWriters().stream()
                    .map(StorageDestinationResolver::resolve)
                    .collect(Collectors.joining("+"));
        }
        if (writer instanceof FallbackEventLogWriter fallback) {
            return resolve(fallback.getPrimaryWriter());
        }
        return resolveFromClass(writer.getClass());
    }

    private static String resolveFromClass(Class<?> writerClass) {
        String className = writerClass.getSimpleName();
        int proxyIdx = className.indexOf("$$");
        if (proxyIdx > 0) {
            className = className.substring(0, proxyIdx);
        }
        return className.toLowerCase(Locale.ROOT)
                .replace("storage", "")
                .replace("eventlogwriter", "");
    }
}
