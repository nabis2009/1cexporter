package com.onec.log.parser.reader;

import com.onec.log.converter.BracketsNodeToEventLogItemConverter;
import com.onec.log.converter.EventLogConverter;
import com.onec.log.converter.EventLogReferenceProvider;
import com.onec.log.converter.EventPresentationMapper;
import com.onec.log.core.CancellationToken;
import com.onec.log.model.EventLogItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    // Uses reflection to verify internal fileStream lifecycle (open after init, null after dispose).
    // Fragile by nature (depends on private field name "fileStream"), but necessary to detect
    // resource leaks that are not observable through the public API alone.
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

            FileInputStream activeStream = (FileInputStream) fileStreamField.get(reader);
            assertThat(activeStream).isNotNull();
            assertThat(activeStream.getChannel().isOpen()).isTrue();

            reader.close();

            assertThat(activeStream.getChannel().isOpen()).isFalse();
            assertThat(fileStreamField.get(reader)).isNull();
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
}
