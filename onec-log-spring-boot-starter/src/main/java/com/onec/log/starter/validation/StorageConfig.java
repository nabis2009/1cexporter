package com.onec.log.starter.validation;

/**
 * Base interface for storage configuration classes.
 *
 * <p>Provides type-safe access to common storage properties,
 * eliminating the need for reflection in {@link ValidStorageConfigValidator}.
 */
public interface StorageConfig {

    boolean isEnabled();

    String getUrl();
}
