package com.onec.log.parser.reader;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.model.ObjectType;
import com.onec.log.parser.OversizedNodeException;
import com.onec.log.testkit.CapturedLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class LgfReaderTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldReadLgfContent() throws Exception {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        String lgfContent = """
            {"1","user-uuid-1","User1","1"},
            {"2","Computer1","1"},
            {"3","App1","1"},
            {"4","Event1","1"},
            {"5","meta-uuid-1","Metadata1","1"},
            {"6","Server1","1"},
            {"7","MainPort1","1"},
            {"8","AddPort1","1"}
            """;
        Files.writeString(lgfPath, lgfContent);

        try (LgfReader reader = new LgfReader(lgfPath.toString())) {
            // Test User (Type 1)
            var user = reader.getReferencedObjectValue(ObjectType.USERS, 1, CancellationToken.NONE);
            assertThat(user.value()).isEqualTo("User1");
            assertThat(user.uuid()).isEqualTo("user-uuid-1");

            // Test Computer (Type 2)
            var computer = reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE);
            assertThat(computer).isEqualTo("Computer1");
        }
    }

    /**
     * A node of the {@code .lgf} that outgrows the pending-data limit is data loss, as in an {@code .lgp}: the
     * amount goes to {@code data.dropped}, the parse error is {@code reason="oversized"}, and a WARN names the
     * file. The read fails with a {@link LogParseException}, and the session fails on it (#147). Red on develop:
     * there it was a plain {@code reason="read"} with nothing dropped and no line.
     */
    @Test
    void oversizedNodeIsReportedAsDataLoss() throws Exception {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        // A node that never closes: the buffer grows past the limit and gets discarded.
        Files.writeString(lgfPath, "{" + "A".repeat(12 * 1024 * 1024));
        ParserMetrics metrics = mock(ParserMetrics.class);

        try (CapturedLog log = CapturedLog.of(LgfReader.class);
             LgfReader reader = new LgfReader(lgfPath.toString(), 10_000, Duration.ofHours(1), metrics)) {
            assertThatThrownBy(() -> reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE))
                    .isInstanceOf(LogParseException.class)
                    .hasCauseInstanceOf(OversizedNodeException.class);

            ArgumentCaptor<Long> dropped = ArgumentCaptor.forClass(Long.class);
            verify(metrics).recordDataDropped(eq(lgfPath.toString()), dropped.capture());
            assertThat(dropped.getValue()).isGreaterThan(10L * 1024 * 1024);
            verify(metrics).recordParseError(lgfPath.toString(), "oversized");
            verify(metrics, never()).recordParseError(lgfPath.toString(), "read");
            assertThat(log.events(Level.WARN)).singleElement()
                    .extracting(ILoggingEvent::getFormattedMessage).asString()
                    .startsWith("Discarded " + dropped.getValue() + " buffered characters in file " + lgfPath);
        }
    }

    /**
     * A reference the {@code .lgf} does not have, even after a full read, is an empty value, but a visible one:
     * every lookup is counted, and a WARN names the reference once per session (#152). Before, the miss left
     * only a DEBUG line.
     */
    @Test
    void missingReferenceIsCountedOnEveryLookupAndLoggedOnce() throws Exception {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{\"2\",\"Computer1\",\"1\"}");
        ParserMetrics metrics = mock(ParserMetrics.class);

        try (CapturedLog log = CapturedLog.of(LgfReader.class);
             LgfReader reader = new LgfReader(lgfPath.toString(), 10_000, Duration.ofHours(1), metrics)) {
            for (int i = 0; i < 3; i++) {
                assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 2, CancellationToken.NONE)).isEmpty();
            }
            assertThat(reader.getReferencedObjectValue(ObjectType.USERS, 7, CancellationToken.NONE).value())
                    .isEmpty();

            verify(metrics, times(3)).recordReferenceMissing(lgfPath.toString(), ObjectType.COMPUTERS);
            verify(metrics).recordReferenceMissing(lgfPath.toString(), ObjectType.USERS);
            assertThat(log.events(Level.WARN)).extracting(ILoggingEvent::getFormattedMessage)
                    .as("one WARN per missing reference, not per lookup")
                    .satisfiesExactly(
                            line -> assertThat(line).startsWith("Reference COMPUTERS 2 is not in " + lgfPath),
                            line -> assertThat(line).startsWith("Reference USERS 7 is not in " + lgfPath));
        }
    }

    /**
     * Within {@link LgfReader#MISSING_REFERENCE_TTL} of a missed full read, a lookup for the same reference only
     * reads on: it finds what is appended to the file, but not what a replacing file has at its start — the
     * whole file is not reread for every event that carries the reference (#152). Past the period a full read
     * runs again and finds it there.
     */
    @Test
    void missedReferenceIsOnlyReadOnUntilTheMemoryExpires() throws Exception {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{\"2\",\"Computer1\",\"1\"}");
        var nanos = new AtomicLong();
        ParserMetrics metrics = mock(ParserMetrics.class);

        try (LgfReader reader = new LgfReader(lgfPath.toString(), 10_000, Duration.ofHours(1), metrics, nanos::get)) {
            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 2, CancellationToken.NONE)).isEmpty();
            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 3, CancellationToken.NONE)).isEmpty();

            // 1C appends the missing reference: reading on finds it.
            Files.writeString(lgfPath, ",\n{\"2\",\"Computer2\",\"2\"}", StandardOpenOption.APPEND);
            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 2, CancellationToken.NONE))
                    .as("appended after the miss — found by reading on")
                    .isEqualTo("Computer2");

            // The .lgf is replaced: the open stream still reads the old file, only a full read sees the new one.
            replace(lgfPath, "{\"2\",\"Computer3\",\"3\"}");
            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 3, CancellationToken.NONE))
                    .as("within the period no full read: the replacing file is not seen")
                    .isEmpty();

            nanos.addAndGet(LgfReader.MISSING_REFERENCE_TTL.plusSeconds(1).toNanos());
            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 3, CancellationToken.NONE))
                    .as("past the period a full read runs again")
                    .isEqualTo("Computer3");
        }
    }

    /**
     * A lookup cut short by a cancellation is not a miss: nothing is counted or logged, nothing is remembered
     * as missing, and the stream stays where it was instead of being reopened for a full read the cancellation
     * would end at once (#148, #152). The caller does not use the answer.
     */
    @Test
    void cancelledLookupIsNotAMiss() throws Exception {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{\"2\",\"Computer1\",\"1\"}");
        ParserMetrics metrics = mock(ParserMetrics.class);

        try (CapturedLog log = CapturedLog.of(LgfReader.class);
             LgfReader reader = new LgfReader(lgfPath.toString(), 10_000, Duration.ofHours(1), metrics)) {
            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE)).isEqualTo("Computer1");
            long position = reader.getPosition();
            replace(lgfPath, "{\"2\",\"Computer1\",\"1\"},\n{\"2\",\"Computer5\",\"5\"}");

            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 5, () -> true)).isEmpty();

            assertThat(reader.getPosition()).as("the stream is not reopened").isEqualTo(position);
            verify(metrics, never()).recordReferenceMissing(any(), any());
            assertThat(log.events(Level.WARN)).isEmpty();
            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 5, CancellationToken.NONE))
                    .as("not remembered as missing: the next lookup reads the whole file and finds it")
                    .isEqualTo("Computer5");
        }
    }

    /** The exception names the missing .lgf: the exporter tells it from a rotated .lgp of the cursor (#153). */
    @Test
    void missingLgfIsNamedInTheException() {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");

        try (LgfReader reader = new LgfReader(lgfPath.toString())) {
            assertThatThrownBy(() -> reader.setPosition(0, CancellationToken.NONE))
                    .isInstanceOfSatisfying(LogFileNotFoundException.class,
                            e -> assertThat(e.getMissingFile()).isEqualTo(lgfPath));
        }
    }

    /** Replaces the file the way a copy over it would: the reader's open stream keeps the old one. */
    private static void replace(Path file, String content) throws IOException {
        Path next = file.resolveSibling(file.getFileName() + ".next");
        Files.writeString(next, content);
        Files.move(next, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    @Test
    void shouldHandleCacheEvictionAndReread() throws Exception {
        Path lgfPath = tempDir.resolve("eviction.lgf");
        String lgfContent = """
            {"1","uuid-1","User1","1"},
            {"2","Computer1","1"},
            {"3","App1","1"}
            """;
        Files.writeString(lgfPath, lgfContent);

        // Max size 1 to force eviction
        try (LgfReader reader = new LgfReader(lgfPath.toString(), 1, java.time.Duration.ofHours(1))) {
            // Read User (Type 1) - Cache: [User]
            var user = reader.getReferencedObjectValue(ObjectType.USERS, 1, CancellationToken.NONE);
            assertThat(user.value()).isEqualTo("User1");

            // Read Computer (Type 2) - Cache: [Computer] (User evicted)
            var computer = reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE);
            assertThat(computer).isEqualTo("Computer1");

            // Read User again - Should trigger re-read from start
            var user2 = reader.getReferencedObjectValue(ObjectType.USERS, 1, CancellationToken.NONE);
            assertThat(user2.value()).isEqualTo("User1");
        }
    }

    @Test
    void closeShouldReleaseFileResources() throws Exception {
        Path lgfPath = tempDir.resolve("close-test.lgf");
        String lgfContent = """
            {"1","uuid-1","User1","1"},
            {"2","Computer1","1"}
            """;
        Files.writeString(lgfPath, lgfContent);

        LgfReader reader = new LgfReader(lgfPath.toString());
        reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE);
        reader.close();

        try (FileChannel channel = FileChannel.open(lgfPath, StandardOpenOption.WRITE)) {
            FileLock lock = channel.tryLock();
            assertThat(lock).as("File should be unlocked after close()").isNotNull();
            lock.release();
        }
    }

    @Test
    void closeCalledMultipleTimesShouldNotThrow() throws Exception {
        Path lgfPath = tempDir.resolve("multi-close.lgf");
        String lgfContent = """
            {"2","Computer1","1"}
            """;
        Files.writeString(lgfPath, lgfContent);

        LgfReader reader = new LgfReader(lgfPath.toString());
        reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE);

        assertThatCode(() -> {
            reader.close();
            reader.close();
            reader.close();
        }).doesNotThrowAnyException();
    }

    @Test
    void closeBeforeAnyReadShouldNotThrow() throws Exception {
        Path lgfPath = tempDir.resolve("close-early.lgf");
        Files.writeString(lgfPath, "");

        LgfReader reader = new LgfReader(lgfPath.toString());

        assertThatCode(reader::close).doesNotThrowAnyException();
    }

    @Test
    void fileStreamShouldBeOpenAfterInitAndClosedAfterDispose() throws Exception {
        Path lgfPath = tempDir.resolve("stream-lifecycle.lgf");
        Files.writeString(lgfPath, "{\"2\",\"Computer1\",\"1\"}");

        Field fileStreamField = LgfReader.class.getDeclaredField("fileStream");
        fileStreamField.setAccessible(true);

        LgfReader reader = new LgfReader(lgfPath.toString());
        assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE)).isEqualTo("Computer1");

        InputStream activeStream = (InputStream) fileStreamField.get(reader);
        assertThat(activeStream).isNotNull().isNotInstanceOf(FileInputStream.class);

        reader.close();

        assertThatThrownBy(activeStream::read).isInstanceOf(IOException.class);
        assertThat(fileStreamField.get(reader)).isNull();
    }

    @Test
    void readWithInterruptedThreadDoesNotBreakSharedLgfStream() throws Exception {
        Path lgfPath = tempDir.resolve("interrupted.lgf");
        Files.writeString(lgfPath, "{\"2\",\"Computer1\",\"1\"},\n{\"2\",\"Computer2\",\"2\"}");

        try (LgfReader reader = new LgfReader(lgfPath.toString())) {
            Thread.currentThread().interrupt();
            try {
                assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE))
                        .isEqualTo("Computer1");
            } finally {
                assertThat(Thread.interrupted()).isTrue();
            }
            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 2, CancellationToken.NONE))
                    .isEqualTo("Computer2");
        }
    }

    @Test
    void deletedLgfWhileOpen_keepsReadingRemainingEntriesThroughOpenStream() throws Exception {
        Path lgfPath = tempDir.resolve("deleted-while-open.lgf");
        // Keep the second entry beyond BracketsListReader's 64 KiB read buffer so it is read through the open channel.
        String padding = "P".repeat(80 * 1024);
        Files.writeString(lgfPath,
                "{\"2\",\"Computer1\",\"1\"},\n{\"2\",\"" + padding + "\",\"2\"},\n{\"2\",\"Computer3\",\"3\"}");

        try (LgfReader reader = new LgfReader(lgfPath.toString())) {
            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE)).isEqualTo("Computer1");

            Files.delete(lgfPath);

            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 3, CancellationToken.NONE)).isEqualTo("Computer3");
        }
    }

    @Test
    void constructorRejectsNonPositiveCacheSizeAndTtl() {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        assertThatThrownBy(() -> new LgfReader(lgfPath.toString(), 0, Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LgfReader(lgfPath.toString(), -5, Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LgfReader(lgfPath.toString(), 10, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LgfReader(lgfPath.toString(), 10, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Срок жизни кеша считается по записи ({@code expireAfterWrite}), а не по обращению:
     * даже горячая ссылка, которую читают постоянно, истекает через {@code ttl} и при
     * подмене {@code 1Cv8.lgf} перечитывается из нового файла (#158).
     */
    @Test
    void expireAfterWriteRefreshesReplacedLgfEvenForHotReference() throws Exception {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfPath, "{\"2\",\"OldComputer\",\"1\"}");
        var nanos = new AtomicLong();
        Duration ttl = Duration.ofMinutes(10);

        try (LgfReader reader = new LgfReader(lgfPath.toString(), 100, ttl, null, nanos::get)) {
            assertThat(reader.getCacheMaxSize()).isEqualTo(100);
            assertThat(reader.getCacheTtl()).isEqualTo(ttl);
            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE))
                    .isEqualTo("OldComputer");

            replace(lgfPath, "{\"2\",\"NewComputer\",\"1\"}");

            // Постоянные обращения до истечения TTL: при expireAfterAccess запись не истекла бы.
            nanos.addAndGet(Duration.ofMinutes(6).toNanos());
            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE))
                    .isEqualTo("OldComputer");

            nanos.addAndGet(Duration.ofMinutes(5).toNanos());
            assertThat(reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE))
                    .as("past expireAfterWrite TTL (11m > 10m), replaced .lgf is reread even though accessed at 6m")
                    .isEqualTo("NewComputer");
        }
    }
}
