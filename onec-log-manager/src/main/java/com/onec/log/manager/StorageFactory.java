package com.onec.log.manager;

import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.exporter.composite.CompositeEventLogWriter;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

public interface StorageFactory {
    Logger LOG = LoggerFactory.getLogger(StorageFactory.class);

    EventLogWriter createStorage(String dataBaseName);

    default EventLogWriter createStorage(String dataBaseName, @Nullable String storageId) {
        return createStorage(dataBaseName);
    }

    /**
     * Creates a storage writer, additionally supplying the per-exporter isolation discriminator
     * (see {@code ExporterKey#storageQualifier()}). Backends thread it into their settings so that
     * several exporters sharing a {@code dataBaseName} stay isolated (cursor id, document id, stream
     * labels, file name). The default implementation ignores the qualifier for backward compatibility.
     *
     * @param dataBaseName     target database name
     * @param storageId        storage backend configuration id, or {@code null} for the active storage
     * @param storageQualifier stable per-exporter discriminator, or {@code null} when not applicable
     * @return the created writer
     */
    default EventLogWriter createStorage(String dataBaseName, @Nullable String storageId,
                                         @Nullable String storageQualifier) {
        return createStorage(dataBaseName, storageId);
    }

    default EventLogWriter createStorages(String dataBaseName, List<String> storageIds) {
        if (storageIds == null || storageIds.size() <= 1) {
            return createStorage(dataBaseName,
                    storageIds != null && !storageIds.isEmpty() ? storageIds.getFirst() : null);
        }

        List<EventLogWriter> writers = new ArrayList<>(storageIds.size());
        List<String> failedIds = new ArrayList<>();

        for (String id : storageIds) {
            try {
                writers.add(createStorage(dataBaseName, id));
            } catch (Exception e) {
                LOG.error("Failed to create storage '{}' for database '{}': {}",
                        id, dataBaseName, e.getMessage(), e);
                failedIds.add(id);
            }
        }

        if (writers.isEmpty()) {
            throw new ConfigurationException(
                    "All storages failed to initialize for database '" + dataBaseName + "': " + failedIds);
        }

        if (!failedIds.isEmpty()) {
            List<String> successIds = storageIds.stream()
                    .filter(id -> !failedIds.contains(id))
                    .toList();
            LOG.warn("Some storages failed to initialize for database '{}': {}. Proceeding with: {}",
                    dataBaseName, failedIds, successIds);
        }

        return writers.size() == 1 ? writers.getFirst() : new CompositeEventLogWriter(writers);
    }
}
