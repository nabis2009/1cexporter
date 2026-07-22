package com.onec.log.manager;

import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.ConfigurationException;

/**
 * Fallback {@link StorageFactory} used when no storage backend is configured.
 *
 * <p>Always throws {@link ConfigurationException} on {@link #createStorage(String)},
 * signaling that a storage backend must be configured before export can start.
 */
public class NoneStorageFactory implements StorageFactory {

    @Override
    public EventLogWriter createStorage(String dataBaseName) {
        throw new ConfigurationException("No storage backend configured. "
                + "Please configure a storage backend (ClickHouse, Elasticsearch, etc.) before starting export.");
    }
}
