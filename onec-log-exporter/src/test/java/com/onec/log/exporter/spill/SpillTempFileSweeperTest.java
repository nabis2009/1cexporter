package com.onec.log.exporter.spill;

import ch.qos.logback.classic.Level;
import com.onec.log.testkit.CapturedLog;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.onec.log.exporter.spill.BreakingDirectoryOpener.listing;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@DisplayName("SpillTempFileSweeper — подметание .tmp по всему дереву спилла (#91, ADR-0020)")
class SpillTempFileSweeperTest {

    @TempDir
    Path spillBase;

    private static final long NOW = 1_800_000_000_000L;
    private static final long OLD_25H = NOW - TimeUnit.HOURS.toMillis(25);
    private static final long FRESH_23H = NOW - TimeUnit.HOURS.toMillis(23);
    private static final long ANCIENT_30D = NOW - TimeUnit.DAYS.toMillis(30);

    @Test
    @DisplayName("сносит просроченные .tmp в брошенных каталогах, но не трогает свежие .tmp, .jsonl, quarantine и сами каталоги")
    void sweepsExpiredTempFilesInAbandonedDirectoriesOnly() throws IOException {
        Path abandonedCh = Files.createDirectories(spillBase.resolve("clickhouse/removed_db-0123456789abcdef"));
        Path abandonedLoki = Files.createDirectories(spillBase.resolve("loki/old_db-_none"));
        Path quarantine = Files.createDirectories(abandonedCh.resolve(DiskSpillWriter.QUARANTINE_DIRECTORY));

        Path expiredTmp1 = Files.write(abandonedCh.resolve("spill-" + OLD_25H + "-1.jsonl.tmp"), new byte[120]);
        Path expiredTmp2 = Files.write(abandonedLoki.resolve("spill-" + OLD_25H + "-2.jsonl.tmp"), new byte[80]);
        Path freshTmp = Files.write(abandonedCh.resolve("spill-" + FRESH_23H + "-3.jsonl.tmp"), new byte[50]);
        Path zeroTsTmp = Files.write(abandonedCh.resolve("spill-0-4.jsonl.tmp"), new byte[30]);
        Path malformedTmp = Files.write(abandonedCh.resolve("spill-broken.jsonl.tmp"), new byte[30]);
        Path undeliveredJsonl = Files.writeString(
                abandonedCh.resolve("spill-" + ANCIENT_30D + "-5.jsonl"), "{}\n");
        Path quarantinedJsonl = Files.writeString(
                quarantine.resolve("spill-" + ANCIENT_30D + "-6-released.jsonl"), "{}\n");
        Path quarantineTmp = Files.write(
                quarantine.resolve("spill-" + OLD_25H + "-7.jsonl.tmp"), new byte[40]);

        try (var sweeper = new SpillTempFileSweeper(spillBase, () -> NOW, Files::newDirectoryStream,
                null, false, 1_000)) {
            SpillTempFileSweeper.SweepResult result = sweeper.sweep();

            assertEquals(2, result.sweptFiles());
            assertEquals(200L, result.freedBytes());
            assertEquals(0, result.unreadableDirectories());
        }

        assertFalse(Files.exists(expiredTmp1), "просроченный .tmp в брошенном каталоге обязан быть удалён");
        assertFalse(Files.exists(expiredTmp2), "просроченный .tmp в другом бэкенде обязан быть удалён");

        assertTrue(Files.exists(freshTmp), "свежий .tmp < 24ч не трогается — защищает живую запись");
        assertTrue(Files.exists(zeroTsTmp), ".tmp с неизвестным возрастом (ts=0) не удаляется");
        assertTrue(Files.exists(malformedTmp), ".tmp вне схемы имени не удаляется");
        assertTrue(Files.exists(undeliveredJsonl), "непроигранный .jsonl в брошенном каталоге не удаляется (ADR-0020)");
        assertTrue(Files.exists(quarantinedJsonl), "файл в quarantine/ не удаляется (ADR-0020)");
        assertTrue(Files.exists(quarantineTmp), "подборщик не спускается глубже уровня буфера");
        assertTrue(Files.isDirectory(abandonedLoki), "пустой каталог буфера сам не удаляется");
    }

    @Test
    @DisplayName("отсутствующий корневой каталог спилла — пустой результат без ошибок")
    void missingBaseDirectoryReturnsNone() {
        Path absent = spillBase.resolve("does-not-exist");

        try (var sweeper = new SpillTempFileSweeper(absent)) {
            SpillTempFileSweeper.SweepResult result = sweeper.sweep();

            assertEquals(SpillTempFileSweeper.SweepResult.NONE, result);
        }
    }

    @Test
    @DisplayName("нечитаемый каталог буфера или бэкенда не мешает подметать соседние каталоги")
    void unreadableDirectoryIsIsolatedAndSiblingsStillSwept() throws IOException {
        Path brokenBuf = Files.createDirectories(spillBase.resolve("clickhouse/broken-1111"));
        Path healthyBuf = Files.createDirectories(spillBase.resolve("clickhouse/healthy-2222"));
        Path brokenDest = Files.createDirectories(spillBase.resolve("elasticsearch"));
        Path expired = Files.write(healthyBuf.resolve("spill-" + OLD_25H + "-1.jsonl.tmp"), new byte[64]);

        BreakingDirectoryOpener opener = new BreakingDirectoryOpener();
        opener.breakListings(
                listing(brokenBuf, SpillFileName.TEMP_FILE_GLOB).or(listing(brokenDest, "*")));

        try (CapturedLog log = CapturedLog.of(SpillTempFileSweeper.class);
             var sweeper = new SpillTempFileSweeper(spillBase, () -> NOW, opener, null, false, 1_000)) {
            SpillTempFileSweeper.SweepResult result = sweeper.sweep();

            assertEquals(1, result.sweptFiles());
            assertEquals(64L, result.freedBytes());
            assertEquals(2, result.unreadableDirectories());
            assertFalse(Files.exists(expired));
            assertEquals(2, log.events(Level.WARN).size());
        }
    }

    @Test
    @DisplayName("не следует по симлинку-каталогу за пределы дерева спилла")
    void doesNotFollowDirectorySymlinks() throws IOException {
        Path outside = Files.createDirectories(spillBase.resolveSibling("outside-target"));
        Path outsideTmp = Files.write(outside.resolve("spill-" + OLD_25H + "-1.jsonl.tmp"), new byte[50]);
        Path destDir = Files.createDirectories(spillBase.resolve("clickhouse"));
        Path link = destDir.resolve("linked-buffer");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("среда не позволяет создавать симлинки: " + e.getMessage());
        }

        try (var sweeper = new SpillTempFileSweeper(spillBase, () -> NOW, Files::newDirectoryStream,
                null, false, 1_000)) {
            SpillTempFileSweeper.SweepResult result = sweeper.sweep();

            assertEquals(0, result.sweptFiles());
            assertTrue(Files.exists(outsideTmp), "файл за симлинком не должен быть затронут");
        } finally {
            Files.deleteIfExists(outsideTmp);
            Files.deleteIfExists(outside);
        }
    }

    @Test
    @DisplayName("обходит настроенный корень-симлинк, но внутри дерева симлинки не разворачивает")
    void followsSymlinkedBaseDirectory() throws IOException {
        Path realRoot = Files.createDirectories(spillBase.resolve("real-root"));
        Path abandoned = Files.createDirectories(realRoot.resolve("clickhouse/removed-4444"));
        Path expired = Files.write(abandoned.resolve("spill-" + OLD_25H + "-1.jsonl.tmp"), new byte[70]);
        Path rootLink = spillBase.resolve("linked-root");
        try {
            Files.createSymbolicLink(rootLink, realRoot);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("среда не позволяет создавать симлинки: " + e.getMessage());
        }

        try (var sweeper = new SpillTempFileSweeper(rootLink, () -> NOW, Files::newDirectoryStream,
                null, false, 1_000)) {
            SpillTempFileSweeper.SweepResult result = sweeper.sweep();

            assertEquals(1, result.sweptFiles());
            assertEquals(70L, result.freedBytes());
            assertFalse(Files.exists(expired));
        }
    }

    @Test
    @DisplayName("планировщик переживает Error на проходе и подметает на следующем тике (#141)")
    void scheduledSweeperSurvivesErrorAndContinuesOnNextTick() throws IOException {
        Path abandoned = Files.createDirectories(spillBase.resolve("loki/dead-3333"));
        Path expired = Files.write(abandoned.resolve("spill-" + OLD_25H + "-1.jsonl.tmp"), new byte[90]);

        AtomicInteger calls = new AtomicInteger();
        AtomicLong clock = new AtomicLong(NOW);
        DiskSpillWriter.DirectoryOpener flaky = (dir, glob) -> {
            if (calls.incrementAndGet() == 1) {
                throw new AssertionError("synthetic Error on first sweep");
            }
            return Files.newDirectoryStream(dir, glob);
        };

        try (CapturedLog log = CapturedLog.of(SpillTempFileSweeper.class);
             var sweeper = new SpillTempFileSweeper(spillBase, clock::get, flaky, null, true, 50)) {
            await().atMost(5, TimeUnit.SECONDS).until(() -> !Files.exists(expired));
            assertTrue(log.events(Level.ERROR).stream()
                    .anyMatch(e -> e.getFormattedMessage().contains("scheduled sweeps will continue")));
        }
    }
}
