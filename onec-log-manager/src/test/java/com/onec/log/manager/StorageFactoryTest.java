package com.onec.log.manager;

import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.exporter.composite.CompositeEventLogWriter;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

@SuppressWarnings("removal") // exercises the deprecated-for-removal createStorages / CompositeEventLogWriter (removed in the 3.0 sweep)
class StorageFactoryTest {

    @Test
    @DisplayName("createStorages should return CompositeEventLogWriter when all storages succeed")
    void createStorages_allSucceed_returnsComposite() {
        EventLogWriter writer1 = mock(EventLogWriter.class);
        EventLogWriter writer2 = mock(EventLogWriter.class);

        StorageFactory factory = new TestStorageFactory(List.of(writer1, writer2), List.of());

        EventLogWriter result = factory.createStorages("testdb", List.of("s1", "s2"));

        assertThat(result).isInstanceOf(CompositeEventLogWriter.class);
    }

    @Test
    @DisplayName("createStorages should skip failed storages and return remaining")
    void createStorages_oneFailsOneSucceeds_returnsRemaining() {
        EventLogWriter writer1 = mock(EventLogWriter.class);

        StorageFactory factory = new TestStorageFactory(List.of(writer1), List.of("s2"));

        EventLogWriter result = factory.createStorages("testdb", List.of("s1", "s2"));

        assertThat(result).isSameAs(writer1);
    }

    @Test
    @DisplayName("createStorages should throw ConfigurationException when all storages fail")
    void createStorages_allFail_throwsConfigurationException() {
        StorageFactory factory = new TestStorageFactory(List.of(), List.of("s1", "s2"));
        List<String> storageIds = List.of("s1", "s2");

        assertThatThrownBy(() -> factory.createStorages("testdb", storageIds))
                .isInstanceOf(ConfigurationException.class)
                .hasMessageContaining("All storages failed");
    }

    @Test
    @DisplayName("createStorages should delegate to single-storage method for single storageId")
    void createStorages_singleId_delegatesToSingleMethod() {
        EventLogWriter writer = mock(EventLogWriter.class);

        StorageFactory factory = new TestStorageFactory(List.of(writer), List.of());

        EventLogWriter result = factory.createStorages("testdb", List.of("s1"));

        assertThat(result).isSameAs(writer);
    }

    @Test
    @DisplayName("createStorages should delegate to single-storage method for null storageIds")
    void createStorages_nullIds_delegatesToSingleMethod() {
        EventLogWriter writer = mock(EventLogWriter.class);

        StorageFactory factory = new TestStorageFactory(List.of(writer), List.of());

        EventLogWriter result = factory.createStorages("testdb", null);

        assertThat(result).isSameAs(writer);
    }

    private static class TestStorageFactory implements StorageFactory {
        private final List<EventLogWriter> successWriters;
        private final List<String> failingIds;
        private int successIndex;

        TestStorageFactory(List<EventLogWriter> successWriters, List<String> failingIds) {
            this.successWriters = successWriters;
            this.failingIds = failingIds;
        }

        @Override
        public EventLogWriter createStorage(String dataBaseName) {
            if (successIndex < successWriters.size()) {
                return successWriters.get(successIndex++);
            }
            throw new IllegalStateException("No more writers");
        }

        @Override
        public EventLogWriter createStorage(String dataBaseName, @Nullable String storageId) {
            if (storageId != null && failingIds.contains(storageId)) {
                throw new IllegalStateException("Simulated failure for storage: " + storageId);
            }
            if (successIndex < successWriters.size()) {
                return successWriters.get(successIndex++);
            }
            throw new IllegalStateException("No more writers");
        }
    }
}
