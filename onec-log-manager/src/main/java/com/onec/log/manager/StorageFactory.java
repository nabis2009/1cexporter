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
     * labels, file name, <b>spill buffer directory</b>). The default implementation ignores the
     * qualifier for backward compatibility.
     *
     * <p><b>Isolation is a property of this overload only.</b> {@link #createStorage(String)},
     * {@link #createStorage(String, String)} and {@link #createStorages(String, List)} supply no
     * qualifier, so every one of their callers shares a single spill buffer per
     * {@code (backend type, dataBaseName)} pair — {@code storageId} cannot stand in for the qualifier,
     * because the same id is reused across info bases and that is precisely what breaks the isolation.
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

    /**
     * Creates a single fan-out writer over several storage backends.
     *
     * @deprecated since 2.6.1, scheduled for removal in 3.0. This method has no production caller;
     * multi-storage is implemented as one isolated exporter per {@code storageId} via
     * {@code ExportersManager.startExporter} (each with its own {@code storageQualifier}, cursor,
     * circuit breaker and spill buffer). The composite it returns
     * ({@link com.onec.log.exporter.composite.CompositeEventLogWriter}) shares a single resume point,
     * which regresses the per-backend gap-free RPO model introduced in 2.5. Use the singular
     * {@link #createStorage(String, String, String)} instead.
     */
    // removal: method itself is deprecated for removal in 3.0 together with CompositeEventLogWriter.
    @SuppressWarnings("removal")
    @Deprecated(since = "2.6.1", forRemoval = true)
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
