package com.onec.log.exporter.spill;

import ch.qos.logback.classic.Level;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.testkit.CapturedLog;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static com.onec.log.exporter.spill.BreakingDirectoryOpener.listing;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Листинг каталога спилла, сломанный посередине (#137, ADR-0014).
 *
 * <p>Итератор {@code DirectoryStream} сообщает об ошибке чтения каталога непроверяемым
 * {@code DirectoryIteratorException}. Каждый обход в {@link DiskSpillWriter} ждал только
 * {@code IOException}, и обёртка проходила мимо всех: из уборки, которая «никогда не бросает», из
 * конструктора, из перезамера на пути записи. Здесь на каждый из семи обходов — тест, что сбой приходит
 * туда, где сбой листинга уже ждали. Каждый краснеет, если этот обход снова читает каталог мимо
 * общего помощника, не снимая обёртку.
 */
@DisplayName("Сбой листинга посреди обхода каталога спилла")
class DiskSpillWriterListingFailureTest {

    @TempDir
    Path tempDir;

    private Path spillDir;
    private Path quarantineDir;
    private final BreakingDirectoryOpener opener = new BreakingDirectoryOpener();
    private SimpleMeterRegistry registry;
    private ExportMetrics metrics;

    @BeforeEach
    void setUp() throws IOException {
        spillDir = Files.createDirectories(tempDir.resolve("spill"));
        quarantineDir = spillDir.resolve(DiskSpillWriter.QUARANTINE_DIRECTORY);
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);
    }

    private DiskSpillWriter writer() {
        return new DiskSpillWriter(spillDir, 100, "test", metrics, null, null, opener);
    }

    private DiskSpillWriter writer(DiskSpillWriter.DirectorySizer sizer) {
        return new DiskSpillWriter(spillDir, 100, "test", metrics, null, sizer, opener);
    }

    /** Файл спилла двухчасовой давности с {@code events} событиями — по TTL в один час он просрочен. */
    private static Path twoHoursOld(Path dir, String name, int events) throws IOException {
        long old = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2);
        Path file = Files.createDirectories(dir).resolve("spill-" + old + "-" + name);
        Files.write(file, Collections.nCopies(events, "{}"));
        return file;
    }

    private static boolean warned(CapturedLog log, String text) {
        return log.events(Level.WARN).stream().anyMatch(e -> e.getFormattedMessage().contains(text));
    }

    @Test
    @DisplayName("конструктор переживает сломанный засев последовательности")
    void constructorSurvivesABrokenSequenceSeed() throws IOException {
        twoHoursOld(spillDir, "1.jsonl", 1);
        twoHoursOld(spillDir, "2.jsonl", 1);
        opener.breakListings(listing(spillDir, DiskSpillWriter.SPILL_FILE_GLOB));

        try (CapturedLog log = CapturedLog.of(DiskSpillWriter.class);
             DiskSpillWriter writer = writer(() -> 0L)) {

            assertEquals(1, opener.brokenListings(), "предпосылка: засев читал каталог, и листинг сломался");
            assertTrue(warned(log, "Cannot read existing spill file names"), "сбой засева — строка WARN");
            assertTrue(Files.exists(writer.write(TestDataGenerator.generateBatch(2))), "и писатель пишет");
        }
    }

    @Test
    @DisplayName("запись спиллит, даже если её перезамер ломается посередине (ADR-0006)")
    void writeSpillsWhenItsReMeasurementBreaks() throws IOException {
        twoHoursOld(spillDir, "1.jsonl", 1);
        twoHoursOld(spillDir, "2.jsonl", 1);
        opener.breakListings(listing(spillDir, DiskSpillWriter.SPILL_FILE_GLOB));

        try (DiskSpillWriter writer = writer()) {
            int brokenBeforeWrite = opener.brokenListings();

            Path written = writer.write(TestDataGenerator.generateBatch(2));

            assertTrue(opener.brokenListings() > brokenBeforeWrite,
                    "предпосылка: первая запись перемерила каталог, и листинг сломался");
            assertTrue(Files.exists(written), "размер буфера не подтверждён, а спилл пишет дальше");
            var unconfirmed = registry.find("onec.log.spill.size.unconfirmed").counter();
            assertNotNull(unconfirmed);
            assertEquals(2.0, unconfirmed.count(), "неудачный замер в конструкторе и в записи");
        }
    }

    @Test
    @DisplayName("пересчёт размера оставляет учтённое значение, если листинг сломался")
    void recalculationKeepsTheTrackedSize() throws IOException {
        try (CapturedLog log = CapturedLog.of(DiskSpillWriter.class);
             DiskSpillWriter writer = writer()) {
            writer.write(TestDataGenerator.generateBatch(2));
            writer.write(TestDataGenerator.generateBatch(2));
            long tracked = writer.getPendingBytes();
            opener.breakListings(listing(spillDir, DiskSpillWriter.SPILL_FILE_GLOB));

            assertDoesNotThrow(writer::recalculateSize);

            assertEquals(1, opener.brokenListings(), "предпосылка: пересчёт читал каталог, и листинг сломался");
            assertEquals(tracked, writer.getPendingBytes());
            assertTrue(warned(log, "Failed to recalculate spill directory size"));
        }
    }

    @Test
    @DisplayName("листинг буфера, сломанный посередине, — IOException")
    void brokenBufferListingIsAnIOException() throws IOException {
        try (DiskSpillWriter writer = writer()) {
            writer.write(TestDataGenerator.generateBatch(2));
            writer.write(TestDataGenerator.generateBatch(2));
            opener.breakListings(listing(spillDir, DiskSpillWriter.SPILL_FILE_GLOB));

            assertThrows(IOException.class, writer::listSpillFiles);
            assertEquals(0, writer.getPendingFileCount(), "гейдж не бросает");
        }
    }

    @Test
    @DisplayName("листинг карантина, сломанный посередине, — IOException")
    void brokenQuarantineListingIsAnIOException() throws IOException {
        twoHoursOld(quarantineDir, "1.jsonl", 1);
        twoHoursOld(quarantineDir, "2.jsonl", 1);

        try (DiskSpillWriter writer = writer()) {
            opener.breakListings(listing(quarantineDir, DiskSpillWriter.SPILL_FILE_GLOB));

            assertThrows(IOException.class, writer::listQuarantineFiles);
            assertEquals(0, writer.getQuarantineFileCount(), "гейдж не бросает");
            assertEquals(0L, writer.getQuarantineBytes(), "гейдж не бросает");
        }
    }

    @Test
    @DisplayName("уборка идёт дальше, если листинг карантина сломался")
    void cleanupGoesOnWhenTheQuarantineListingBreaks() throws IOException {
        Path expired = twoHoursOld(spillDir, "1.jsonl", 1);
        twoHoursOld(quarantineDir, "2.jsonl", 1);
        twoHoursOld(quarantineDir, "3.jsonl", 1);

        try (CapturedLog log = CapturedLog.of(DiskSpillWriter.class);
             DiskSpillWriter writer = writer()) {
            opener.breakListings(listing(quarantineDir, DiskSpillWriter.SPILL_FILE_GLOB));

            DiskSpillWriter.CleanupResult result = writer.cleanup(1, false);

            assertEquals(1, opener.brokenListings(), "предпосылка: листинг карантина сломался");
            assertTrue(warned(log, "Failed to list spill quarantine"));
            assertEquals(1, result.deletedByTtl(), "TTL буфера отработал");
            assertFalse(Files.exists(expired));
        }
    }

    @Test
    @DisplayName("уборка идёт дальше, если листинг осиротевших .tmp сломался")
    void cleanupGoesOnWhenTheTempSweepBreaks() throws IOException {
        Path expired = twoHoursOld(spillDir, "1.jsonl", 1);
        twoHoursOld(spillDir, "2.jsonl.tmp", 1);
        twoHoursOld(spillDir, "3.jsonl.tmp", 1);

        try (CapturedLog log = CapturedLog.of(DiskSpillWriter.class);
             DiskSpillWriter writer = writer()) {
            opener.breakListings(listing(spillDir, DiskSpillWriter.TEMP_FILE_GLOB));

            DiskSpillWriter.CleanupResult result = writer.cleanup(1, false);

            assertTrue(opener.brokenListings() > 0, "предпосылка: листинг .tmp сломался");
            assertTrue(warned(log, "Failed to sweep orphaned temp files"));
            assertEquals(1, result.deletedByTtl(), "TTL буфера отработал");
            assertFalse(Files.exists(expired));
        }
    }

    @Test
    @DisplayName("уборка сообщает сломанный листинг буфера, а не бросает")
    void cleanupReportsABrokenBufferListing() throws IOException {
        Path first = twoHoursOld(spillDir, "1.jsonl", 1);
        Path second = twoHoursOld(spillDir, "2.jsonl", 1);

        try (CapturedLog log = CapturedLog.of(DiskSpillWriter.class);
             DiskSpillWriter writer = writer()) {
            opener.breakListings(listing(spillDir, DiskSpillWriter.SPILL_FILE_GLOB));

            DiskSpillWriter.CleanupResult result = writer.cleanup(1, false);

            assertEquals(1, opener.brokenListings(), "предпосылка: листинг буфера сломался");
            assertTrue(warned(log, "Failed to cleanup spill directory"));
            assertFalse(result.hasDeleted(), "листинг не дочитан — по нему ничего не удаляется");
            assertTrue(Files.exists(first) && Files.exists(second));
        }
    }

    @Test
    @DisplayName("сломанный листинг буфера не стирает того, что TTL карантина уже удалил")
    void cleanupReportsWhatQuarantineTtlDeletedBeforeTheBufferListingBroke() throws IOException {
        Path released = twoHoursOld(quarantineDir, "1-released.jsonl", 5);
        twoHoursOld(spillDir, "2.jsonl", 1);
        twoHoursOld(spillDir, "3.jsonl", 1);

        try (DiskSpillWriter writer = writer()) {
            opener.breakListings(listing(spillDir, DiskSpillWriter.SPILL_FILE_GLOB));

            DiskSpillWriter.CleanupResult result = writer.cleanup(1, false);

            assertEquals(1, opener.brokenListings(), "предпосылка: листинг буфера сломался");
            assertFalse(Files.exists(released), "предпосылка: TTL карантина файл удалил");
            assertEquals(1, result.deletedByTtl(), "удалённое до сбоя — в итоге уборки");
            assertEquals(5, result.releasedEventsLost(), "потеря отпустившего курсор файла не пропадает");
        }
    }
}
