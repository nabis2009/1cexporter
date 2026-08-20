package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerAware;
import com.onec.log.exporter.file.FileExportFormat;
import com.onec.log.exporter.file.FileStorage;
import com.onec.log.exporter.file.FileStorageSettings;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.manager.StorageFactory;
import com.onec.log.model.EventLogItem;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import com.onec.log.starter.properties.OnecLogSpillProperties;

@ExtendWith(MockitoExtension.class)
class SpillStorageFactoryDecoratorTest {

    @Mock
    private StorageFactory delegate;

    @TempDir
    Path tempDir;

    private OnecLogSpillProperties createSpillConfig(String directory) {
        OnecLogSpillProperties spill = new OnecLogSpillProperties();
        spill.setDirectory(directory);
        spill.setMaxSizeMb(100);
        spill.setReplayIntervalSeconds(30);
        return spill;
    }

    @Test
    void constructorWithNullDelegateThrowsException() {
        OnecLogSpillProperties spillConfig = createSpillConfig(tempDir.toString());

        assertThatThrownBy(() -> new SpillStorageFactoryDecorator(null, spillConfig, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("delegate must not be null");
    }

    @Test
    void constructorWithNullSpillConfigThrowsException() {
        assertThatThrownBy(() -> new SpillStorageFactoryDecorator(delegate, null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("spillConfig must not be null");
    }

    @Test
    void constructorWithNullDirectoryDoesNotThrow() {
        OnecLogSpillProperties spillConfig = createSpillConfig(null);
        assertThatCode(() -> new SpillStorageFactoryDecorator(delegate, spillConfig, null))
                .doesNotThrowAnyException();
    }

    @Test
    void constructorWithBlankDirectoryDoesNotThrow() {
        OnecLogSpillProperties spillConfig = createSpillConfig("   ");
        assertThatCode(() -> new SpillStorageFactoryDecorator(delegate, spillConfig, null))
                .doesNotThrowAnyException();
    }

    @Test
    void createStorageReturnsFallbackEventLogWriter() throws Exception {
        OnecLogSpillProperties spillConfig = createSpillConfig(tempDir.toString());
        CircuitBreakerAwareWriter primaryWriter = new CircuitBreakerAwareWriter();
        when(delegate.createStorage("testdb")).thenReturn(primaryWriter);

        SpillStorageFactoryDecorator decorator = new SpillStorageFactoryDecorator(delegate, spillConfig, null);

        try (EventLogWriter result = decorator.createStorage("testdb")) {
            assertThat(result).isInstanceOf(FallbackEventLogWriter.class);
        }
    }

    /**
     * The property must reach the writer, not just validate. A test that builds a writer from ready
     * settings would not see a broken "property → constructor" hand-off.
     */
    @Test
    void passesCloseDrainTimeoutToTheFallbackWriter() throws Exception {
        OnecLogSpillProperties spillConfig = createSpillConfig(tempDir.toString());
        spillConfig.setCloseDrainTimeoutMs(7500);
        when(delegate.createStorage("testdb")).thenReturn(new SimpleWriter());

        SpillStorageFactoryDecorator decorator = new SpillStorageFactoryDecorator(delegate, spillConfig, null);

        try (EventLogWriter result = decorator.createStorage("testdb")) {
            assertThat(((FallbackEventLogWriter) result).getCloseBudget().drainTimeoutMs()).isEqualTo(7500L);
        }
    }

    /**
     * The drain spends the exporter's close budget rather than adding to it, so the writer needs to know
     * how large that budget is. {@code max(1, graceful + force)} mirrors
     * {@code EventLogExporter.closeResourcesInParallel} — with both timeouts at zero the budget floors at
     * one second instead of collapsing to nothing.
     */
    @Test
    void passesCloseBudgetFromShutdownSettings() throws Exception {
        OnecLogSpillProperties spillConfig = createSpillConfig(tempDir.toString());
        when(delegate.createStorage("testdb")).thenReturn(new SimpleWriter());

        SpillStorageFactoryDecorator decorator =
                new SpillStorageFactoryDecorator(delegate, spillConfig, null, 10, 1);
        try (EventLogWriter result = decorator.createStorage("testdb")) {
            assertThat(((FallbackEventLogWriter) result).getCloseBudget().budgetMs()).isEqualTo(11_000L);
        }

        SpillStorageFactoryDecorator zeroed =
                new SpillStorageFactoryDecorator(delegate, spillConfig, null, 0, 0);
        try (EventLogWriter result = zeroed.createStorage("testdb")) {
            assertThat(((FallbackEventLogWriter) result).getCloseBudget().budgetMs()).isEqualTo(1_000L);
        }
    }

    @Test
    void createStorageWithNonCircuitBreakerAwareWriterStillWorks() throws Exception {
        OnecLogSpillProperties spillConfig = createSpillConfig(tempDir.toString());
        SimpleWriter primaryWriter = new SimpleWriter();
        when(delegate.createStorage("testdb")).thenReturn(primaryWriter);

        SpillStorageFactoryDecorator decorator = new SpillStorageFactoryDecorator(delegate, spillConfig, null);

        try (EventLogWriter result = decorator.createStorage("testdb")) {
            assertThat(result).isInstanceOf(FallbackEventLogWriter.class);
        }
    }

    @Test
    void createStorageForFileStorageIsNotWrappedWithSpill() throws Exception {
        // File storage shares the local disk with the spill buffer, so it must NOT be wrapped:
        // spill would add no durability and would advance the cursor on a false "durable" signal.
        OnecLogSpillProperties spillConfig = createSpillConfig(tempDir.toString());
        FileStorageSettings settings = new FileStorageSettings();
        settings.setOutputDirectory(tempDir);
        settings.setFormat(FileExportFormat.JSON);
        FileStorage fileWriter = new FileStorage(settings, tempDir.resolve("file-cursor.json"), null);
        when(delegate.createStorage("filedb")).thenReturn(fileWriter);

        SpillStorageFactoryDecorator decorator = new SpillStorageFactoryDecorator(delegate, spillConfig, null);

        try (EventLogWriter result = decorator.createStorage("filedb")) {
            assertThat(result)
                    .as("file storage must be returned unwrapped (spill disabled for it)")
                    .isSameAs(fileWriter)
                    .isNotInstanceOf(FallbackEventLogWriter.class);
        }
    }

    @Test
    void createStorageWithStorageIdDelegatesToDelegate() throws Exception {
        OnecLogSpillProperties spillConfig = createSpillConfig(tempDir.toString());
        CircuitBreakerAwareWriter primaryWriter = new CircuitBreakerAwareWriter();
        when(delegate.createStorage("testdb", "storage-1")).thenReturn(primaryWriter);

        SpillStorageFactoryDecorator decorator = new SpillStorageFactoryDecorator(delegate, spillConfig, null);

        try (EventLogWriter result = decorator.createStorage("testdb", "storage-1")) {
            assertThat(result).isInstanceOf(FallbackEventLogWriter.class);
        }
    }

    @Test
    void resolveStorageStateSupplierWithCircuitBreakerAwareWriter() {
        OnecLogSpillProperties spillConfig = createSpillConfig(tempDir.toString());
        SpillStorageFactoryDecorator decorator = new SpillStorageFactoryDecorator(delegate, spillConfig, null);

        CircuitBreakerAwareWriter writer = new CircuitBreakerAwareWriter();
        Supplier<CircuitBreaker.State> supplier = decorator.resolveStorageStateSupplier(writer);

        assertThat(supplier.get()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void resolveStorageStateSupplierWithNonCircuitBreakerAwareWriter() {
        OnecLogSpillProperties spillConfig = createSpillConfig(tempDir.toString());
        SpillStorageFactoryDecorator decorator = new SpillStorageFactoryDecorator(delegate, spillConfig, null);

        SimpleWriter writer = new SimpleWriter();
        Supplier<CircuitBreaker.State> supplier = decorator.resolveStorageStateSupplier(writer);

        assertThat(supplier.get()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void resolveStorageStateSupplierDelegatesCircuitBreakerState() {
        OnecLogSpillProperties spillConfig = createSpillConfig(tempDir.toString());
        SpillStorageFactoryDecorator decorator = new SpillStorageFactoryDecorator(delegate, spillConfig, null);

        CircuitBreakerAwareWriter writer = new CircuitBreakerAwareWriter();
        writer.setState(CircuitBreaker.State.OPEN);
        Supplier<CircuitBreaker.State> supplier = decorator.resolveStorageStateSupplier(writer);

        assertThat(supplier.get()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    void spillDirectoryResolvesWithConfiguredPath() throws Exception {
        OnecLogSpillProperties spillConfig = createSpillConfig(tempDir.toString());
        CircuitBreakerAwareWriter primaryWriter = new CircuitBreakerAwareWriter();
        when(delegate.createStorage("my-db")).thenReturn(primaryWriter);

        SpillStorageFactoryDecorator decorator = new SpillStorageFactoryDecorator(delegate, spillConfig, null);

        try (EventLogWriter result = decorator.createStorage("my-db")) {
            assertThat(result).isNotNull();
        }
    }

    @Test
    void spillDirectoryResolvesWithDefaultPath() throws Exception {
        OnecLogSpillProperties spillConfig = createSpillConfig(null);
        CircuitBreakerAwareWriter primaryWriter = new CircuitBreakerAwareWriter();
        when(delegate.createStorage("testdb")).thenReturn(primaryWriter);

        SpillStorageFactoryDecorator decorator = new SpillStorageFactoryDecorator(delegate, spillConfig, null);

        try (EventLogWriter result = decorator.createStorage("testdb")) {
            assertThat(result).isNotNull();
        }
    }

    @SuppressWarnings("java:S1186")
    private static final class CircuitBreakerAwareWriter implements EventLogWriter, CircuitBreakerAware {
        private CircuitBreaker.State state = CircuitBreaker.State.CLOSED;

        void setState(CircuitBreaker.State state) {
            this.state = state;
        }

        @Override
        public CircuitBreaker.State getCircuitBreakerState() {
            return state;
        }

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(@NotNull List<EventLogItem> entities) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void close() {
        }
    }

    @SuppressWarnings("java:S1186")
    private static final class SimpleWriter implements EventLogWriter {
        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(@NotNull List<EventLogItem> entities) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void close() {
        }
    }
}
