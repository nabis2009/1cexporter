package com.onec.log.parser.reader;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.ObjectType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicBoolean;

import com.github.benmanes.caffeine.cache.stats.CacheStats;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParserGapsTest {

    @TempDir
    Path tempDir;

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
