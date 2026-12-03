package com.onec.log.starter;

import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.StorageException;
import com.onec.log.exporter.StorageDestinationResolver;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerAware;
import com.onec.log.exporter.file.FileExportFormat;
import com.onec.log.exporter.file.FileStorage;
import com.onec.log.exporter.file.FileStorageSettings;
import com.onec.log.exporter.spill.FallbackEventLogWriter;
import com.onec.log.exporter.spill.SpillReplayService;
import com.onec.log.exporter.spill.DiskSpillWriter;
import com.onec.log.manager.StorageFactory;
import com.onec.log.model.EventLogItem;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Files;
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

    // --- 2.9 (#53): каталог спилла изолирован по storageQualifier, спилловые gauge — по экспортёру.

    private static final String QA = "a1b2c3d4e5f60718";
    private static final String QB = "f0e9d8c7b6a51423";

    /** Гонит один батч в спилл: primary падает ретраибельно, поэтому батч уходит на диск. */
    private static void spillOneBatch(EventLogWriter writer) {
        try {
            writer.writeEventLogDataAsync(TestDataGenerator.generateBatch(1)).join();
        } catch (RuntimeException _) {
            // SpilledToBufferException — штатный сигнал «батч на диске», а не отказ теста
        }
    }

    private Path spillDirOf(EventLogWriter primary, String db, String suffix) {
        return tempDir.resolve(StorageDestinationResolver.resolve(primary)).resolve(db + "-" + suffix);
    }

    private Path legacyDirOf(EventLogWriter primary, String db) {
        return tempDir.resolve(StorageDestinationResolver.resolve(primary)).resolve(db);
    }

    private static long spillFileCount(Path dir) throws Exception {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (var files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".jsonl")).count();
        }
    }

    @Test
    void spillDirectoryIsIsolatedByStorageQualifier() throws Exception {
        SpillStorageFactoryDecorator decorator =
                new SpillStorageFactoryDecorator(delegate, createSpillConfig(tempDir.toString()), null);
        FailingWriter primaryA = new FailingWriter();
        FailingWriter primaryB = new FailingWriter();
        when(delegate.createStorage("db", "s1", QA)).thenReturn(primaryA);
        when(delegate.createStorage("db", "s1", QB)).thenReturn(primaryB);

        try (EventLogWriter a = decorator.createStorage("db", "s1", QA);
             EventLogWriter b = decorator.createStorage("db", "s1", QB)) {
            spillOneBatch(a);
            spillOneBatch(b);

            assertThat(spillFileCount(spillDirOf(primaryA, "db", QA))).isEqualTo(1);
            assertThat(spillFileCount(spillDirOf(primaryB, "db", QB))).isEqualTo(1);
            assertThat(legacyDirOf(primaryA, "db"))
                    .describedAs("до правки оба батча ложились в общий каталог БД")
                    .doesNotExist();
        }
    }

    @Test
    void unqualifiedWriterUsesSentinelDirectoryNotTheLegacyOne() throws Exception {
        SpillStorageFactoryDecorator decorator =
                new SpillStorageFactoryDecorator(delegate, createSpillConfig(tempDir.toString()), null);
        FailingWriter primary = new FailingWriter();
        when(delegate.createStorage("db")).thenReturn(primary);

        try (EventLogWriter writer = decorator.createStorage("db")) {
            spillOneBatch(writer);

            assertThat(spillFileCount(spillDirOf(primary, "db", "_none"))).isEqualTo(1);
            assertThat(legacyDirOf(primary, "db"))
                    .describedAs("легаси-каталог обязан остаться ничьей целью записи — его вычерпывает миграция")
                    .doesNotExist();
        }
    }

    /**
     * Порядок в этом тесте значим и потому зафиксирован явно: сначала спилл неквалифицированного
     * writer'а, потом создание квалифицированного, потом снова спилл первого. С легаси-fallback
     * исход зависел бы от этого порядка (миграция увела бы уже записанный файл), с сентинелом — нет.
     */
    @Test
    void unqualifiedAndQualifiedWritersDoNotDrainEachOther() throws Exception {
        SpillStorageFactoryDecorator decorator =
                new SpillStorageFactoryDecorator(delegate, createSpillConfig(tempDir.toString()), null);
        FailingWriter plain = new FailingWriter();
        FailingWriter qualified = new FailingWriter();
        when(delegate.createStorage("db")).thenReturn(plain);
        when(delegate.createStorage("db", "s1", QA)).thenReturn(qualified);

        try (EventLogWriter unqualified = decorator.createStorage("db")) {
            spillOneBatch(unqualified);

            try (EventLogWriter withQualifier = decorator.createStorage("db", "s1", QA)) {
                spillOneBatch(withQualifier);
                spillOneBatch(unqualified);

                assertThat(spillFileCount(spillDirOf(plain, "db", "_none"))).isEqualTo(2);
                assertThat(spillFileCount(spillDirOf(qualified, "db", QA))).isEqualTo(1);
            }
        }
    }

    @Test
    void migratesLegacySpillFilesIntoQualifiedDirectory() throws Exception {
        SpillStorageFactoryDecorator decorator =
                new SpillStorageFactoryDecorator(delegate, createSpillConfig(tempDir.toString()), null);
        FailingWriter primary = new FailingWriter();
        when(delegate.createStorage("db", "s1", QA)).thenReturn(primary);
        Path legacy = legacyDirOf(primary, "db");
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("spill-1000-7.jsonl"), "{}");

        try (EventLogWriter ignored = decorator.createStorage("db", "s1", QA)) {
            assertThat(spillDirOf(primary, "db", QA).resolve("spill-1000-7.jsonl")).exists();
            assertThat(legacy.resolve("spill-1000-7.jsonl")).doesNotExist();
        }
    }

    @Test
    void adoptedFilesAreCountedInSizeBudgetAtWriterConstruction() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        SpillStorageFactoryDecorator decorator =
                new SpillStorageFactoryDecorator(delegate, createSpillConfig(tempDir.toString()), metrics);
        FailingWriter primary = new FailingWriter();
        when(delegate.createStorage("db", "s1", QA)).thenReturn(primary);
        Path legacy = legacyDirOf(primary, "db");
        Files.createDirectories(legacy);
        Files.write(legacy.resolve("spill-1000-7.jsonl"), new byte[120]);

        try (EventLogWriter ignored = decorator.createStorage("db", "s1", QA)) {
            // pending.files перечитывает каталог живьём и был бы зелёным при любом порядке;
            // pending.bytes засевается в конструкторе writer'а — только он и пинит, что миграция
            // отработала ДО него.
            assertThat(registry.get("onec.log.spill.pending.bytes")
                    .tags("destination", StorageDestinationResolver.resolve(primary),
                            "exporter", "db", "qualifier", QA)
                    .gauge().value()).isEqualTo(120.0);
        }
    }

    @Test
    void spillGaugesAreRegisteredPerExporterNotPerDestination() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        SpillStorageFactoryDecorator decorator =
                new SpillStorageFactoryDecorator(delegate, createSpillConfig(tempDir.toString()), metrics);
        when(delegate.createStorage("db", "s1", QA)).thenReturn(new FailingWriter());
        when(delegate.createStorage("db", "s2", QB)).thenReturn(new FailingWriter());

        try (EventLogWriter a = decorator.createStorage("db", "s1", QA);
             EventLogWriter b = decorator.createStorage("db", "s2", QB)) {
            assertThat(a).isNotNull();
            assertThat(b).isNotNull();
            // Одинаковое имя БД намеренно: фикс «только по exporter» оставил бы тест красным.
            assertThat(registry.find("onec.log.spill.pending.files").gauges())
                    .describedAs("Micrometer молча оставляет первую регистрацию одного и того же id")
                    .hasSize(2);
        }
    }

    @Test
    void passesQuarantineThresholdAndExporterIdentityToReplay() throws Exception {
        OnecLogSpillProperties spillConfig = createSpillConfig(tempDir.toString());
        spillConfig.setQuarantineAfterFailures(5);
        when(delegate.createStorage("db", "s1", QA)).thenReturn(new FailingWriter());

        SpillStorageFactoryDecorator decorator = new SpillStorageFactoryDecorator(delegate, spillConfig, null);
        try (EventLogWriter result = decorator.createStorage("db", "s1", QA)) {
            SpillReplayService.Settings settings = ((FallbackEventLogWriter) result).getReplaySettings();
            assertThat(settings.quarantineAfterFailures()).isEqualTo(5);
            assertThat(settings.exporterName()).isEqualTo("db");
            assertThat(settings.storageQualifier()).isEqualTo(QA);
        }
    }

    /**
     * The quarantine alert reads a gauge, and the counters must exist before the first event — a
     * series born on the first quarantine is invisible to {@code rate()} until the second (#112).
     */
    @Test
    void quarantineMetersAreRegisteredWithTheBuffer() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        SpillStorageFactoryDecorator decorator =
                new SpillStorageFactoryDecorator(delegate, createSpillConfig(tempDir.toString()), metrics);
        FailingWriter primary = new FailingWriter();
        when(delegate.createStorage("db", "s1", QA)).thenReturn(primary);
        Path quarantine = spillDirOf(primary, "db", QA).resolve(DiskSpillWriter.QUARANTINE_DIRECTORY);
        Files.createDirectories(quarantine);
        Files.write(quarantine.resolve("spill-2000-1.jsonl"), new byte[64]);

        try (EventLogWriter ignored = decorator.createStorage("db", "s1", QA)) {
            String destination = StorageDestinationResolver.resolve(primary);
            String[] tags = {"destination", destination, "exporter", "db", "qualifier", QA};
            assertThat(registry.get("onec.log.spill.quarantine.files").tags(tags).gauge().value()).isEqualTo(1.0);
            assertThat(registry.get("onec.log.spill.quarantine.bytes").tags(tags).gauge().value()).isEqualTo(64.0);
            assertThat(registry.get("onec.log.spill.oldest.held.age").tags(tags).gauge().value()).isZero();
            assertThat(registry.get("onec.log.spill.replay.failures").tags(tags).counter().count()).isZero();
            assertThat(registry.get("onec.log.events.spill.quarantined").tags(tags).counter().count()).isZero();
        }
    }

    @Test
    void spillGaugeFollowsWriterOfLatestSession() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        SpillStorageFactoryDecorator decorator =
                new SpillStorageFactoryDecorator(delegate, createSpillConfig(tempDir.toString()), metrics);
        FailingWriter primary = new FailingWriter();
        when(delegate.createStorage("db", "s1", QA)).thenReturn(primary);

        try (EventLogWriter first = decorator.createStorage("db", "s1", QA)) {
            assertThat(first).isNotNull();
        }
        Path dir = spillDirOf(primary, "db", QA);
        Files.createDirectories(dir);
        Files.write(dir.resolve("spill-2000-1.jsonl"), new byte[120]);

        try (EventLogWriter second = decorator.createStorage("db", "s1", QA)) {
            assertThat(second).isNotNull();
            // Без перерегистрации gauge остался бы привязан к writer'у первой сессии, чей
            // currentSizeBytes засеян нулём, и серия замерла бы навсегда.
            assertThat(registry.get("onec.log.spill.pending.bytes")
                    .tags("destination", StorageDestinationResolver.resolve(primary),
                            "exporter", "db", "qualifier", QA)
                    .gauge().value()).isEqualTo(120.0);
        }
    }

    @SuppressWarnings("java:S1186")
    private static final class FailingWriter implements EventLogWriter {
        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(@NotNull List<EventLogItem> entities) {
            return CompletableFuture.failedFuture(new StorageException("primary is down"));
        }

        @Override
        public void close() {
        }
    }
}
