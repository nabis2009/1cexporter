package com.onec.log.core;

import com.onec.log.model.EventLogPosition;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Factory for creating {@link EventLogReader} instances.
 *
 * <p>This abstraction enables dependency injection and testability by decoupling
 * reader creation from the export orchestrator.
 *
 * @see EventLogReader
 * @see EventLogExporterSettings
 */
@FunctionalInterface
public interface EventLogReaderFactory {

    /**
     * Creates a new event log reader configured with the given settings.
     *
     * @param settings the export configuration settings; must not be null
     * @param position the cursor position to resume from, or {@code null} to start from beginning
     * @return a new reader instance configured to read from the specified position
     * @throws com.onec.log.core.exception.ConfigurationException if settings are invalid
     */
    EventLogReader createReader(@NotNull EventLogExporterSettings settings, @Nullable EventLogPosition position);
}
