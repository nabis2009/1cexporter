package com.onec.log.manager;

import java.util.Optional;

/**
 * SPI for providing the active storage configuration at runtime.
 *
 * <p>Implemented by the server module's {@code StorageService} to bridge
 * UI-configured storage entries to the export pipeline. When no property-based
 * storage factory is configured, {@code DynamicStorageFactory} uses this
 * provider to create the appropriate {@link com.onec.log.core.EventLogWriter}.
 */
public interface ActiveStorageProvider {

    /**
     * Returns the currently active storage configuration, if any.
     *
     * @return active config or empty if no storage is configured via UI
     */
    Optional<DynamicStorageConfig> getActiveStorageConfig();

    /**
     * Returns the storage configuration for a specific storage ID.
     *
     * @param storageId the storage identifier
     * @return storage config or empty if not found
     */
    default Optional<DynamicStorageConfig> getStorageConfig(String storageId) {
        return Optional.empty();
    }
}
