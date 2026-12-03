package com.onec.log.parser.reader;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.ObjectType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicBoolean;

import com.github.benmanes.caffeine.cache.stats.CacheStats;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class ParserGapsTest {

    @TempDir
    Path tempDir;

    /**
     * A node that outgrows the pending-data limit must be reported as data loss, with the amount, and
     * must not look like end of file.
     *
     * <p>Red without the change: {@code BracketsListReader} discarded the buffer and returned
     * {@code null}, which is exactly how {@code LgpReader} signals EOF — the caller stopped reading
     * the file, recorded nothing, and the real error only surfaced on the next call as a generic
     * {@code reason="read"} parse error.
     */
    @Test
    void oversizedNodeIsReportedAsLossNotEndOfFile() throws IOException {
        Path lgfFile = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfFile, "{}");

        // A node that never closes: the buffer grows past the limit and gets discarded.
        Path lgpFile = tempDir.resolve("oversized.lgp");
        Files.writeString(lgpFile, "{" + "A".repeat(12 * 1024 * 1024));

        ParserMetrics metrics = mock(ParserMetrics.class);
        try (LgfReader lgfReader = new LgfReader(lgfFile.toString());
             LgpReader reader = new LgpReader(new LgpReaderConfig(
                     lgpFile.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN,
                     5, metrics, null, null))) {

            assertThatThrownBy(() -> reader.readNextEventLogItem(() -> false))
                    .as("отброшенные данные не должны выглядеть как конец файла")
                    .isInstanceOf(LogParseException.class);

            ArgumentCaptor<Long> dropped = ArgumentCaptor.forClass(Long.class);
            verify(metrics).recordDataDropped(eq("oversized.lgp"), dropped.capture());
            assertThat(dropped.getValue()).isGreaterThan(10L * 1024 * 1024);
            verify(metrics).recordParseError("oversized.lgp", "oversized");
        }
    }

    @Test
    void testLgpReaderCancellation() throws IOException {
        Path lgfFile = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfFile, "{}");

        Path lgpFile = tempDir.resolve("test.lgp");
        String event = "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Comment\", 0, \"\", \"\", 0, 0, 0, 1}";
        Files.writeString(lgpFile, event + "," + event);

        try (LgfReader lgfReader = new LgfReader(lgfFile.toString());
             LgpReader reader = new LgpReader(new LgpReaderConfig(lgpFile.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN))) {

            AtomicBoolean cancelled = new AtomicBoolean(false);
            CancellationToken token = cancelled::get;

            EventLogItem item1 = reader.readNextEventLogItem(token);
            assertThat(item1).isNotNull();

            cancelled.set(true);
            EventLogItem item2 = reader.readNextEventLogItem(token);
            assertThat(item2).as("Should return null when cancelled").isNull();
        }
    }

    @Test
    void testLgpReaderEmptyFile() throws IOException {
        Path lgfFile = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfFile, "{}");
        Path lgpFile = tempDir.resolve("empty.lgp");
        Files.createFile(lgpFile);

        try (LgfReader lgfReader = new LgfReader(lgfFile.toString());
             LgpReader reader = new LgpReader(new LgpReaderConfig(lgpFile.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN))) {
            EventLogItem item = reader.readNextEventLogItem(() -> false);
            assertThat(item).isNull();
        }
    }

    @Test
    void testLgpReaderMalformedEvent() throws IOException {
        Path lgfFile = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfFile, "{}");
        Path lgpFile = tempDir.resolve("malformed.lgp");
        Files.writeString(lgpFile, "{ \"not\", \"a\", \"valid\", \"event\" }");

        try (LgfReader lgfReader = new LgfReader(lgfFile.toString());
             LgpReader reader = new LgpReader(new LgpReaderConfig(lgpFile.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN))) {
            EventLogItem item = reader.readNextEventLogItem(() -> false);
            assertThat(item).as("Malformed event should return null").isNull();
        }
    }

    @Test
    void readNextEventLogItem_returnsTailAfterMoreThan100kSkippedEvents() throws IOException {
        // C-1 regression: more than the old hard cap (MAX_SKIP_ITERATIONS = 100_000) of events
        // filtered out by skipEventsBeforeDate must NOT truncate the file. The valid tail event
        // must be returned. Before the fix, readEventLogItemData returned null (an EOF signal)
        // after 100_000 skips, so EventLogFileReader abandoned the file's tail (silent data loss).
        Path lgfFile = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfFile, "{}");

        // Decade-wide gaps so the result is independent of the machine time zone (the converter
        // UTC-normalizes the event date before the skipEventsBeforeDate comparison).
        LocalDateTime oldBase = LocalDateTime.of(2000, 1, 1, 0, 0);
        LocalDateTime threshold = LocalDateTime.of(2010, 1, 1, 0, 0);
        LocalDateTime tailDate = LocalDateTime.of(2020, 1, 1, 0, 0);
        int skippable = 100_001; // strictly more than the old 100_000 cap

        Path lgpFile = tempDir.resolve("bulk.lgp");
        writeFilteredThenTail(lgpFile, oldBase, skippable, tailDate, "TAIL");

        try (LgfReader lgfReader = new LgfReader(lgfFile.toString());
             LgpReader reader = new LgpReader(new LgpReaderConfig(
                     lgpFile.toString(), ZoneId.systemDefault(), lgfReader, threshold))) {

            EventLogItem item = reader.readNextEventLogItem(() -> false);

            assertThat(item)
                    .as("tail event after %d skipped events must not be lost", skippable)
                    .isNotNull();
            assertThat(item.getComment()).isEqualTo("TAIL");
        }
    }

    private static void writeFilteredThenTail(Path lgpFile, LocalDateTime oldBase, int skippable,
                                              LocalDateTime tailDate, String tailComment) throws IOException {
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
        try (BufferedWriter w = Files.newBufferedWriter(lgpFile)) {
            for (int i = 0; i < skippable; i++) {
                w.write(event(oldBase.plusSeconds(i).format(fmt), "old"));
                w.write(",");
            }
            w.write(event(tailDate.format(fmt), tailComment));
        }
    }

    private static String event(String date, String comment) {
        return "{\"" + date + "\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \""
                + comment + "\", 0, \"\", \"\", 0, 0, 0, 1}";
    }

    @Test
    void testLgpReaderFilterByDate() throws IOException {
        Path lgfFile = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfFile, "{}");
        Path lgpFile = tempDir.resolve("filter.lgp");

        String oldEvent = "{\"20200101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Old\", 0, \"\", \"\", 0, 0, 0, 1}";
        String newEvent = "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"New\", 0, \"\", \"\", 0, 0, 0, 2}";
        Files.writeString(lgpFile, oldEvent + "," + newEvent);

        try (LgfReader lgfReader = new LgfReader(lgfFile.toString());
             LgpReader reader = new LgpReader(new LgpReaderConfig(lgpFile.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.of(2022, 1, 1, 0, 0)))) {
            EventLogItem item = reader.readNextEventLogItem(() -> false);
            assertThat(item).isNotNull();
            assertThat(item.getComment()).isEqualTo("New");
        }
    }

    @Test
    void testLgfReaderFileNotFound() {
        try (LgfReader reader = new LgfReader(tempDir.resolve("non_existent.lgf").toString())) {
            assertThatThrownBy(reader::getPosition)
                    .isInstanceOf(LogFileNotFoundException.class);
        }
    }

    @Test
    void testLgfReaderCache() throws IOException {
        Path lgfFile = tempDir.resolve("cache.lgf");
        String content = "{2, \"Comp1\", 1}, {2, \"Comp2\", 2}";
        Files.writeString(lgfFile, content);

        try (LgfReader reader = new LgfReader(lgfFile.toString())) {
            String val1 = reader.getObjectValue(ObjectType.COMPUTERS, 1, () -> false);
            assertThat(val1).isEqualTo("Comp1");

            String val1Cached = reader.getObjectValue(ObjectType.COMPUTERS, 1, () -> false);
            assertThat(val1Cached).isEqualTo("Comp1");

            CacheStats cacheStats = reader.getObjectsCacheStats();
            assertThat(cacheStats).isNotNull();
            assertThat(cacheStats.hitCount()).isGreaterThan(0);
        }
    }

    @Test
    void testLgfReaderReferencedCache() throws IOException {
        Path lgfFile = tempDir.resolve("ref_cache.lgf");
        String content = "{1, \"uuid-1\", \"User 1\", 10}";
        Files.writeString(lgfFile, content);

        try (LgfReader reader = new LgfReader(lgfFile.toString())) {
            LgfReader.ReferencedObjectValue ref = reader.getReferencedObjectValue(ObjectType.USERS, 10, () -> false);
            assertThat(ref.value()).isEqualTo("User 1");
            assertThat(ref.uuid()).isEqualTo("uuid-1");
        }
    }

    @Test
    void testLgpReaderMalformedTransactionData() throws IOException {
        Path lgfFile = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfFile, "{}");
        Path lgpFile = tempDir.resolve("bad_guid.lgp");

        String badEvent = "{\"20230101000000\", \"N\", {\"not_a_guid\"}, 0, 0, 0, 0, 0, \"I\", \"Bad\", 0, \"\", \"\", 0, 0, 0, 1}";
        Files.writeString(lgpFile, badEvent);

        try (LgfReader lgfReader = new LgfReader(lgfFile.toString());
             LgpReader reader = new LgpReader(new LgpReaderConfig(lgpFile.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN))) {
            EventLogItem item = reader.readNextEventLogItem(() -> false);
            assertThat(item).as("Event should not be dropped due to malformed transaction data").isNotNull();
            assertThat(item.getComment()).isEqualTo("Bad");
            assertThat(item.getTransactionNumber()).isZero();
            assertThat(item.getTransactionDateTime()).isNull();
        }
    }

    @Test
    void testLgfReaderMalformedFile() throws IOException {
        Path lgfFile = tempDir.resolve("bad.lgf");
        Files.writeString(lgfFile, "{ \"this\" : \"is not brackets format\" }");

        try (LgfReader reader = new LgfReader(lgfFile.toString())) {
            assertThat(reader.getPosition()).isGreaterThanOrEqualTo(0);

            String result = reader.getObjectValue(ObjectType.USERS, 1, CancellationToken.NONE);
            assertThat(result).isEmpty();
        }
    }
}
