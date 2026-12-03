package com.onec.log.parser.reader;

import com.onec.log.converter.BracketsNodeToEventLogItemConverter;
import com.onec.log.converter.EventLogConverter;
import com.onec.log.converter.EventLogReferenceProvider;
import com.onec.log.converter.EventPresentationMapper;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.ConversionCancelledException;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.core.exception.ReferenceResolutionException;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.MockLogFileGenerator;
import com.onec.log.testkit.ReadFileDeletion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LgpReaderTest {

    private final EventPresentationMapper presentationMapper = new EventPresentationMapper();

    @TempDir
    Path tempDir;

    @Test
    void testResumeReading() throws IOException {
        // Create LGF mock
        File lgfFile = tempDir.resolve("1Cv8.lgf").toFile();
        try (FileOutputStream fos = new FileOutputStream(lgfFile)) {
            fos.write("{}".getBytes(StandardCharsets.UTF_8));
        }
        
        // Create LGP with 2 events
        File lgpFile = tempDir.resolve("20230101000000.lgp").toFile();
        
        String event1 = "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Comment1\", 0, \"\", \"\", 0, 0, 0, 1}";
        String event2 = "{\"20230101000001\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Comment2\", 0, \"\", \"\", 0, 0, 0, 2}";
        String input = event1 + "," + event2;
        
        try (FileOutputStream fos = new FileOutputStream(lgpFile)) {
            fos.write(input.getBytes(StandardCharsets.UTF_8));
        }
        
        try (LgfReader lgfReader = new LgfReader(lgfFile.getAbsolutePath())) {
            LgpReader reader1 = new LgpReader(new LgpReaderConfig(lgpFile.getAbsolutePath(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN));

            CancellationToken token = () -> false;

            EventLogItem item1 = reader1.readNextEventLogItem(token);
            assertThat(item1).as("Item1 should not be null").isNotNull();
            assertThat(item1.getComment()).isEqualTo("Comment1");

            long pos = item1.getEndPosition();

            reader1.close();

            // Resume
            LgpReader reader2 = new LgpReader(new LgpReaderConfig(lgpFile.getAbsolutePath(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN));
            reader2.setPosition(pos);

            EventLogItem item2 = reader2.readNextEventLogItem(token);
            assertThat(item2).as("Item2 should not be null").isNotNull();
            assertThat(item2.getComment()).isEqualTo("Comment2");

            reader2.close();
        }
    }

    @Test
    void closeShouldReleaseFileResources() throws IOException {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");

        Path lgpPath = tempDir.resolve("close-test.lgp");
        String event = "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Comment\", 0, \"\", \"\", 0, 0, 0, 1}";
        Files.writeString(lgpPath, event);

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString())) {
            LgpReader reader = new LgpReader(new LgpReaderConfig(lgpPath.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN));

            reader.readNextEventLogItem(() -> false);
            reader.close();

            try (FileChannel channel = FileChannel.open(lgpPath, StandardOpenOption.WRITE)) {
                FileLock lock = channel.tryLock();
                assertThat(lock).as("LGP file should be unlocked after close()").isNotNull();
                lock.release();
            }
        }
    }

    @Test
    void closeCalledMultipleTimesShouldNotThrow() throws IOException {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");

        Path lgpPath = tempDir.resolve("multi-close.lgp");
        String event = "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Comment\", 0, \"\", \"\", 0, 0, 0, 1}";
        Files.writeString(lgpPath, event);

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString())) {
            LgpReader reader = new LgpReader(new LgpReaderConfig(lgpPath.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN));

            reader.readNextEventLogItem(() -> false);

            assertThatCode(() -> {
                reader.close();
                reader.close();
                reader.close();
            }).doesNotThrowAnyException();
        }
    }

    @Test
    void closeBeforeAnyReadShouldNotThrow() throws IOException {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");

        Path lgpPath = tempDir.resolve("close-early.lgp");
        Files.writeString(lgpPath, "");

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString())) {
            LgpReader reader = new LgpReader(new LgpReaderConfig(lgpPath.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN));

            assertThatCode(reader::close).doesNotThrowAnyException();
        }
    }

    @Test
    void setPositionMultipleTimesShouldNotLeakFileDescriptors() throws IOException {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");

        Path lgpPath = tempDir.resolve("leak-test.lgp");
        String event1 = "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Comment1\", 0, \"\", \"\", 0, 0, 0, 1}";
        String event2 = "{\"20230101000001\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Comment2\", 0, \"\", \"\", 0, 0, 0, 2}";
        Files.writeString(lgpPath, event1 + "," + event2);

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString())) {
            LgpReader reader = new LgpReader(new LgpReaderConfig(lgpPath.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN));

            CancellationToken token = () -> false;
            EventLogItem item = reader.readNextEventLogItem(token);
            assertThat(item).isNotNull();

            for (int i = 0; i < 10; i++) {
                reader.setPosition(0);
            }

            reader.close();

            try (FileChannel channel = FileChannel.open(lgpPath, StandardOpenOption.WRITE)) {
                FileLock lock = channel.tryLock();
                assertThat(lock).as("File should be unlocked after repeated setPosition + close").isNotNull();
                lock.release();
            }
        }
    }

    // Uses reflection to verify internal fileStream lifecycle (NIO InputStream open after init, null after dispose).
    // Fragile by nature (depends on private field name "fileStream"), but necessary to detect
    // resource leaks and confirm NIO Files.newInputStream opening (#163) not observable through the public API alone.
    @Test
    void fileStreamShouldBeOpenAfterInitAndClosedAfterDispose() throws Exception {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");

        Path lgpPath = tempDir.resolve("init-leak.lgp");
        Files.writeString(lgpPath, "some content");

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString())) {
            LgpReader reader = new LgpReader(new LgpReaderConfig(lgpPath.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN));

            Field fileStreamField = LgpReader.class.getDeclaredField("fileStream");
            fileStreamField.setAccessible(true);

            reader.readNextEventLogItem(() -> false);

            InputStream activeStream = (InputStream) fileStreamField.get(reader);
            assertThat(activeStream).isNotNull().isNotInstanceOf(FileInputStream.class);

            reader.close();

            assertThatThrownBy(activeStream::read).isInstanceOf(IOException.class);
            assertThat(fileStreamField.get(reader)).isNull();
        }
    }

    /**
     * #163: Files.newInputStream открывает NIO-канал с setUninterruptible(), поэтому прерванный поток
     * не обрывает чтение с ClosedByInterruptException (в отличие от FileChannel.open + Channels.newInputStream).
     */
    @Test
    void readWithInterruptedThreadDoesNotCloseStreamWithClosedByInterrupt() throws IOException {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");

        Path lgpPath = tempDir.resolve("20230101000000.lgp");
        String event = "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"InterruptedRead\", 0, \"\", \"\", 0, 0, 0, 1}";
        Files.writeString(lgpPath, event);

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString());
             LgpReader reader = new LgpReader(new LgpReaderConfig(lgpPath.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN))) {
            Thread.currentThread().interrupt();
            try {
                EventLogItem item = reader.readNextEventLogItem(() -> false);
                assertThat(item).isNotNull();
                assertThat(item.getComment()).isEqualTo("InterruptedRead");
            } finally {
                assertThat(Thread.interrupted()).as("interrupt flag must remain set").isTrue();
            }
        }
    }

    @Test
    void externalConverterConstructorShouldReadEvents() throws IOException {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");

        Path lgpPath = tempDir.resolve("20230101000000.lgp");
        String event = "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"ExtConverterComment\", 0, \"\", \"\", 0, 0, 0, 1}";
        Files.writeString(lgpPath, event);

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString())) {
            EventLogReferenceProvider refProvider = LgpReader.createReferenceProvider(lgfReader);
            EventLogConverter converter = new BracketsNodeToEventLogItemConverter(
                    refProvider, ZoneId.systemDefault(), LocalDateTime.MIN, presentationMapper);

            try (converter) {
                LgpReader reader = new LgpReader(lgpPath.toString(), lgfReader, converter);
                EventLogItem item = reader.readNextEventLogItem(() -> false);
                assertThat(item).as("Should read event with external converter").isNotNull();
                assertThat(item.getComment()).isEqualTo("ExtConverterComment");
                reader.close();
            }
        }
    }

    /**
     * A cancellation that cut the conversion of an event short is "cancelled" in the reader's contract — no
     * event — and not a skipped event: the next session reads it again (#148). Red without the catch: the
     * exception went on to the caller.
     */
    @Test
    void conversionCancelledMidwayIsNoEventAndNoSkip() throws IOException {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");
        Path lgpPath = tempDir.resolve("20230101000000.lgp");
        Files.writeString(lgpPath, "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Cancelled\", 0, \"\", \"\", 0, 0, 0, 1}");
        var stop = new AtomicBoolean();
        EventLogConverter converter = mock(EventLogConverter.class);
        when(converter.convert(any(), any(), anyLong(), anyLong(), any())).thenAnswer(_ -> {
            stop.set(true); // the stop arrives while the event's references are being resolved
            throw new ConversionCancelledException("Resolving the references of the event was cancelled");
        });
        ParserMetrics parserMetrics = mock(ParserMetrics.class);

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString());
             LgpReader reader = new LgpReader(lgpPath.toString(), lgfReader, converter, parserMetrics)) {
            assertThat(reader.readNextEventLogItem(stop::get)).isNull();
        }
        verify(converter).convert(any(), any(), anyLong(), anyLong(), any());
        verify(parserMetrics, never()).recordEventSkipped(any());
        verify(parserMetrics, never()).recordEventParsed(any(), anyLong());
    }

    /**
     * A failure of the reference resolution goes on to the caller — the session fails on it — and is not a
     * skipped event (#147). Green on develop too: the reader never caught it; the converter did.
     */
    @Test
    void referenceResolutionFailureGoesOnAndIsNoSkip() throws IOException {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");
        Path lgpPath = tempDir.resolve("20230101000000.lgp");
        Files.writeString(lgpPath, "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Broken\", 0, \"\", \"\", 0, 0, 0, 1}");
        var failure = new ReferenceResolutionException("20230101000000.lgp", 42L,
                new LogParseException("Failed to read next node from LGF file: 1Cv8.lgf"));
        EventLogConverter converter = mock(EventLogConverter.class);
        when(converter.convert(any(), any(), anyLong(), anyLong(), any())).thenThrow(failure);
        ParserMetrics parserMetrics = mock(ParserMetrics.class);

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString());
             LgpReader reader = new LgpReader(lgpPath.toString(), lgfReader, converter, parserMetrics)) {
            assertThatThrownBy(() -> reader.readNextEventLogItem(() -> false)).isSameAs(failure);
        }
        verify(parserMetrics, never()).recordEventSkipped(any());
        verify(parserMetrics, never()).recordEventParsed(any(), anyLong());
    }

    /** The exception names the missing .lgp: the exporter tells a rotated cursor file from a missing .lgf (#153). */
    @Test
    void missingLgpIsNamedInTheException() throws IOException {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");
        Path lgpPath = tempDir.resolve("20230101000000.lgp");

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString());
             LgpReader reader = new LgpReader(new LgpReaderConfig(lgpPath.toString(), ZoneId.systemDefault(),
                     lgfReader, LocalDateTime.MIN))) {
            assertThatThrownBy(() -> reader.setPosition(0))
                    .isInstanceOfSatisfying(LogFileNotFoundException.class,
                            e -> assertThat(e.getMissingFile()).isEqualTo(lgpPath));
        }
    }

    @Test
    void externalConverterShouldNotBeClosedOnDispose() throws IOException {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");

        Path lgpPath = tempDir.resolve("20230101000000.lgp");
        String event1 = "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Event1\", 0, \"\", \"\", 0, 0, 0, 1}";
        String event2 = "{\"20230101000001\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Event2\", 0, \"\", \"\", 0, 0, 0, 2}";
        Files.writeString(lgpPath, event1 + "," + event2);

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString())) {
            EventLogReferenceProvider refProvider = LgpReader.createReferenceProvider(lgfReader);
            EventLogConverter converter = new BracketsNodeToEventLogItemConverter(
                    refProvider, ZoneId.systemDefault(), LocalDateTime.MIN, presentationMapper);

            try (converter) {
                // First reader: read event, then close
                LgpReader reader1 = new LgpReader(lgpPath.toString(), lgfReader, converter);
                EventLogItem item1 = reader1.readNextEventLogItem(() -> false);
                assertThat(item1).isNotNull();
                assertThat(item1.getComment()).isEqualTo("Event1");
                reader1.close();

                // Second reader with same converter: should still work
                LgpReader reader2 = new LgpReader(lgpPath.toString(), lgfReader, converter);
                EventLogItem item2 = reader2.readNextEventLogItem(() -> false);
                assertThat(item2).as("Converter should still be usable after first reader closed").isNotNull();
                // Second reader starts from beginning (no setPosition), so reads Event1 again
                assertThat(item2.getComment()).isEqualTo("Event1");
                reader2.close();
            }
        }
    }

    @Test
    void externalConverterConstructorShouldRejectNullConverter() throws IOException {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString())) {
            var thrown = assertThatThrownBy(() -> new LgpReader("test.lgp", lgfReader, null));
            thrown.isInstanceOf(NullPointerException.class);
            thrown.hasMessageContaining("converter");
        }
    }

    @Test
    void createReferenceProviderShouldRejectNullLgfReader() {
        var thrown = assertThatThrownBy(() -> LgpReader.createReferenceProvider(null));
        thrown.isInstanceOf(NullPointerException.class);
        thrown.hasMessageContaining("lgfReader");
    }

    // Uses reflection to verify internal converter lifecycle (ownsConverter flag, closed state).
    // Fragile by nature, but necessary to detect ownership semantics not observable through public API.
    @Test
    void ownedConverterShouldBeClosedOnDispose() throws Exception {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");

        Path lgpPath = tempDir.resolve("owned-converter.lgp");
        String event = "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"Comment\", 0, \"\", \"\", 0, 0, 0, 1}";
        Files.writeString(lgpPath, event);

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString())) {
            LgpReader reader = new LgpReader(new LgpReaderConfig(lgpPath.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN));

            Field ownsConverterField = LgpReader.class.getDeclaredField("ownsConverter");
            ownsConverterField.setAccessible(true);
            assertThat(ownsConverterField.getBoolean(reader)).isTrue();

            Field converterField = LgpReader.class.getDeclaredField("converter");
            converterField.setAccessible(true);
            BracketsNodeToEventLogItemConverter ownedConverter =
                    (BracketsNodeToEventLogItemConverter) converterField.get(reader);

            reader.close();

            Field closedField = BracketsNodeToEventLogItemConverter.class.getDeclaredField("closed");
            closedField.setAccessible(true);
            assertThat(((java.util.concurrent.atomic.AtomicBoolean) closedField.get(ownedConverter)).get()).isTrue();
        }
    }

    @Test
    void startOffsetExceedingFileSizeShouldResetToZero() throws IOException {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{}");

        Path lgpPath = tempDir.resolve("offset-reset.lgp");
        String event = "{\"20230101000000\", \"N\", {\"0\",\"0\"}, 0, 0, 0, 0, 0, \"I\", \"ResetComment\", 0, \"\", \"\", 0, 0, 0, 1}";
        Files.writeString(lgpPath, event);

        try (LgfReader lgfReader = new LgfReader(lgfPath.toString())) {
            LgpReader reader = new LgpReader(new LgpReaderConfig(lgpPath.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN));
            reader.setPosition(999_999);

            EventLogItem item = reader.readNextEventLogItem(() -> false);
            assertThat(item).as("Should read from beginning after offset reset").isNotNull();
            assertThat(item.getComment()).isEqualTo("ResetComment");
            reader.close();
        }
    }

    /**
     * #161: заменённым читатель признаёт файл, только дочитав его до чистого конца, когда по пути уже другой файл
     * (ключи файлов разные). Не открытый, не заменённый, не дочитанный и удалённый без замены файл — не замена.
     */
    @Test
    void isReplaced_onlyOnceTheFileIsReadToItsEndAndItsPathHoldsAnotherFile() throws Exception {
        Path lgf = tempDir.resolve("1Cv8.lgf");
        MockLogFileGenerator.generateLgfFile(lgf);
        Path kept = tempDir.resolve("20230101000000.lgp");
        MockLogFileGenerator.generateLgpFile(kept, 1);
        Path lgp = tempDir.resolve("20230101120000.lgp");
        MockLogFileGenerator.generateLgpFile(lgp, 2);
        assumeTrue(Files.readAttributes(lgp, BasicFileAttributes.class).fileKey() != null,
                "файловая система без ключей файлов (Windows)");

        try (LgfReader lgfReader = new LgfReader(lgf.toString());
             LgpReader keptReader = new LgpReader(new LgpReaderConfig(
                     kept.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN));
             LgpReader reader = new LgpReader(new LgpReaderConfig(
                     lgp.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN))) {
            assertThat(keptReader.readNextEventLogItem(() -> false).getComment()).isEqualTo("Comment 0");
            assertThat(keptReader.readNextEventLogItem(() -> false)).isNull();
            assertThat(keptReader.isReplaced()).as("дочитан, но по пути тот же файл").isFalse();

            assertThat(reader.isReplaced()).as("файл ещё не открыт").isFalse();
            assertThat(reader.readNextEventLogItem(() -> false).getComment()).isEqualTo("Comment 0");
            Path replacement = tempDir.resolve("replacement.tmp");
            MockLogFileGenerator.generateLgpFile(replacement, 1);
            Files.move(replacement, lgp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            assertThat(reader.isReplaced()).as("хвост прежнего файла ещё не прочитан").isFalse();

            assertThat(reader.readNextEventLogItem(() -> false).getComment()).isEqualTo("Comment 1");
            assertThat(reader.readNextEventLogItem(() -> false)).isNull();
            assertThat(reader.isReplaced()).isTrue();

            Files.delete(lgp);
            assertThat(reader.isReplaced()).as("файл удалён без замены").isFalse();

            reader.close();
            assertThat(reader.isReplaced()).as("закрытый читатель файла не держит").isFalse();
        }
    }

    /**
     * T4 (#161). Файл удалён посреди чтения: открытый дескриптор держит его, и читатель отдаёт оставшиеся
     * события, без {@code IllegalStateException}. Наблюдатель удаления освобождал читатель, и хвост терялся.
     * Файл больше буферов разбора: хвост читается через дескриптор, а не из уже прочитанного.
     */
    @Test
    void deletedFileIsReadToItsEnd() throws Exception {
        Path lgf = tempDir.resolve("1Cv8.lgf");
        MockLogFileGenerator.generateLgfFile(lgf);
        Path lgp = tempDir.resolve("20230101000000.lgp");
        int events = 5_000;
        MockLogFileGenerator.generateLgpFile(lgp, events);
        assertThat(Files.size(lgp)).as("файл должен быть больше буферов разбора").isGreaterThan(256 * 1024);

        try (LgfReader lgfReader = new LgfReader(lgf.toString());
             LgpReader reader = new LgpReader(new LgpReaderConfig(
                     lgp.toString(), ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN))) {
            assertThat(reader.readNextEventLogItem(() -> false).getComment()).isEqualTo("Comment 0");

            Files.delete(lgp);
            Thread.sleep(ReadFileDeletion.NOTICE_MS);

            List<String> rest = new ArrayList<>();
            EventLogItem item;
            while ((item = reader.readNextEventLogItem(() -> false)) != null) {
                rest.add(item.getComment());
            }
            assertThat(rest).hasSize(events - 1).endsWith("Comment " + (events - 1));
        }
    }
}
