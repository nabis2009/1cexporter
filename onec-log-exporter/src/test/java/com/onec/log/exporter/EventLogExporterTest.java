package com.onec.log.exporter;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogReader;
import com.onec.log.core.EventLogReaderFactory;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.EventLogReaderTimeoutException;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.SpilledToBufferException;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.intThat;
import static org.mockito.Mockito.*;

class EventLogExporterTest {

    @TempDir
    Path tempDir;

    private EventLogExporterSettings settings;
    private EventLogWriter writer;
    private EventLogPositionReader positionReader;
    private EventLogReader reader;
    private EventLogReaderFactory readerFactory;
    private Logger logger;

    @BeforeEach
    void setUp() {
        settings = mock(EventLogExporterSettings.class);
        writer = mock(EventLogWriter.class);
        positionReader = mock(EventLogPositionReader.class);
        reader = mock(EventLogReader.class);
        readerFactory = mock(EventLogReaderFactory.class);
        logger = mock(Logger.class);

        when(settings.getLogFolder()).thenReturn(tempDir.toString());
        when(settings.getPortion()).thenReturn(10);
        when(settings.getWritingMaxDop()).thenReturn(1);
        when(settings.getCollectedFactor()).thenReturn(2);
        when(settings.getReadingTimeout()).thenReturn(1);
        when(settings.getRetryAttempts()).thenReturn(3);
        when(settings.getRetryBaseDelayMs()).thenReturn(1000L);
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(30);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(5);
        when(settings.getIdlePauseMs()).thenReturn(50L);
    }

    @Test
    void testConstructorValidatesSettings() {
        // Log folder null or empty
        when(settings.getLogFolder()).thenReturn(null);
        Assertions.assertThrows(InvalidExportConfigurationException.class,
            () -> new EventLogExporter(settings, writer, positionReader, readerFactory, logger));

        when(settings.getLogFolder()).thenReturn("");
        Assertions.assertThrows(InvalidExportConfigurationException.class,
            () -> new EventLogExporter(settings, writer, positionReader, readerFactory, logger));

        // Log folder doesn't exist
        when(settings.getLogFolder()).thenReturn(tempDir.resolve("non_existent").toString());
        Assertions.assertThrows(InvalidExportConfigurationException.class,
            () -> new EventLogExporter(settings, writer, positionReader, readerFactory, logger));

        when(settings.getLogFolder()).thenReturn(tempDir.toString());

        // WritingMaxDop <= 0
        when(settings.getWritingMaxDop()).thenReturn(0);
        Assertions.assertThrows(InvalidExportConfigurationException.class,
            () -> new EventLogExporter(settings, writer, positionReader, readerFactory, logger));
        when(settings.getWritingMaxDop()).thenReturn(1);

        // CollectedFactor <= 0
        when(settings.getCollectedFactor()).thenReturn(0);
        Assertions.assertThrows(InvalidExportConfigurationException.class,
            () -> new EventLogExporter(settings, writer, positionReader, readerFactory, logger));
        when(settings.getCollectedFactor()).thenReturn(2);

        // Portion <= 0
        when(settings.getPortion()).thenReturn(0);
        Assertions.assertThrows(InvalidExportConfigurationException.class,
            () -> new EventLogExporter(settings, writer, positionReader, readerFactory, logger));
        when(settings.getPortion()).thenReturn(10);

        // ReadingTimeout <= 0
        when(settings.getReadingTimeout()).thenReturn(0);
        Assertions.assertThrows(InvalidExportConfigurationException.class,
            () -> new EventLogExporter(settings, writer, positionReader, readerFactory, logger));
    }

    @Test
    @Timeout(10)
    void testStartAndStop() throws Exception {
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        var item = TestDataGenerator.createMinimal();
        when(reader.readNextEventLogItem(any())).thenReturn(item).thenReturn(null);

        CountDownLatch writeLatch = new CountDownLatch(1);
        when(writer.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            writeLatch.countDown();
            return CompletableFuture.completedFuture(null);
        });

        EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger);

        AtomicBoolean token = new AtomicBoolean(false);

        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception _) {
                // Expected during shutdown
            }
        });
        thread.start();

        writeLatch.await(5, TimeUnit.SECONDS);
        token.set(true);
        thread.join(2000);

        verify(readerFactory, atLeastOnce()).createReader(eq(settings), any());
        exporter.close();
    }

    /**
     * The second half of the "a failing backend must not resume from zero" chain: a failed read never
     * reaches {@code No previous position found. Starting from beginning.} The first half — that
     * Elasticsearch and OpenSearch actually fail the read instead of answering {@code null} — is pinned
     * by {@code ElasticSearchStorageUnitTest} and {@code OpenSearchStorageTest} (GitLab #74).
     */
    @Test
    void testInitializationFailure() {
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.failedFuture(new RuntimeException("DB down")));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        try (EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger)) {
            AtomicBoolean token = new AtomicBoolean(false);
            Assertions.assertThrows(ExportConnectionException.class, () -> exporter.start(token));
        }
    }

    @Test
    void testCloseHandlesExceptions() throws Exception {
        when(readerFactory.createReader(any(), any())).thenReturn(reader);
        doThrow(new RuntimeException("Reader close failed")).when(reader).close();
        doThrow(new RuntimeException("Writer close failed")).when(writer).close();

        EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger);

        Assertions.assertThrows(EventLogExporterException.class, exporter::close);
    }

    @Test
    @Timeout(10)
    void testWriterTaskRetriesOnFailure() throws Exception {
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        var item = TestDataGenerator.createMinimal();
        AtomicInteger readCount = new AtomicInteger(0);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            if (readCount.incrementAndGet() <= 1) {
                return item;
            }
            return null;
        });

        AtomicInteger writeAttempts = new AtomicInteger(0);
        CountDownLatch retryLatch = new CountDownLatch(2);
        when(writer.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            retryLatch.countDown();
            if (writeAttempts.incrementAndGet() < 3) {
                return CompletableFuture.failedFuture(new RuntimeException("Transient failure"));
            }
            return CompletableFuture.completedFuture(null);
        });

        EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger);
        AtomicBoolean token = new AtomicBoolean(false);

        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception _) {
                // Expected during shutdown
            }
        });
        thread.start();

        retryLatch.await(5, TimeUnit.SECONDS);
        token.set(true);
        thread.join(3000);

        Assertions.assertTrue(writeAttempts.get() >= 2, "Expected at least 2 write attempts");
        exporter.close();
    }

    @Test
    @Timeout(10)
    void testWriterTaskRecordsLostItemsAfterMaxRetries() throws Exception {
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        var item = TestDataGenerator.createMinimal();
        AtomicInteger readCount = new AtomicInteger(0);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            if (readCount.incrementAndGet() <= 1) {
                return item;
            }
            return null;
        });

        when(writer.writeEventLogDataAsync(any()))
            .thenReturn(CompletableFuture.failedFuture(new RuntimeException("Permanent failure")));

        var registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger, metrics);
        AtomicBoolean token = new AtomicBoolean(false);

        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception _) {
                // Expected during shutdown
            }
        });
        thread.start();

        await().atMost(5, SECONDS).until(() -> counterTotal(registry, "onec.log.events.lost") > 0);
        token.set(true);
        thread.join(2000);
        exporter.close();

        // The single item is accounted once, by the exporter — the only owner of the loss counter
        // (ADR-0012).
        Assertions.assertEquals(1L, counterTotal(registry, "onec.log.events.lost"));
    }

    /**
     * An {@link Error} thrown by the storage synchronously fails the session, and the batch the writer
     * died on is abandoned, not confirmed (ADR-0013). This writer persists no cursor, so nothing re-reads
     * the batch: its events count as lost, once, when it is abandoned (ADR-0012), and not as discarded.
     * Before #126 the Error took the batch with it unaccounted; before #134 the session lived on without
     * its writer until stopped.
     */
    @Test
    @Timeout(10)
    void testSynchronousErrorFailsTheSessionAndCountsLostWithoutCursor() throws Exception {
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        var item = TestDataGenerator.createMinimal();
        AtomicInteger readCount = new AtomicInteger(0);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            if (readCount.incrementAndGet() <= 1) {
                return item;
            }
            return null;
        });

        when(writer.writeEventLogDataAsync(any())).thenThrow(new Error("thrown by the storage itself"));

        var registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger, metrics);
        var failure = new AtomicReference<Exception>();

        Thread thread = new Thread(() -> {
            try {
                exporter.start(new AtomicBoolean(false));
            } catch (Exception e) {
                failure.set(e);
            }
        });
        thread.start();
        thread.join(5000);
        Assertions.assertFalse(thread.isAlive(), "nobody stops the session: it fails by itself");
        exporter.close();

        Assertions.assertInstanceOf(EventLogExporterException.class, failure.get());
        Assertions.assertInstanceOf(Error.class, failure.get().getCause());
        Assertions.assertEquals(1L, counterTotal(registry, "onec.log.events.lost"));
        Assertions.assertEquals(0.0, registry.find("onec.log.events.discarded")
                .tag("reason", ExportMetrics.DISCARD_REASON_IN_FLIGHT).counters().stream()
                .mapToDouble(Counter::count).sum());
    }

    @Test
    @Timeout(10)
    void testMultipleWriterTasksConcurrent() throws Exception {
        when(settings.getWritingMaxDop()).thenReturn(3);
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        AtomicInteger itemCount = new AtomicInteger(0);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            if (itemCount.incrementAndGet() <= 30) {
                return TestDataGenerator.createMinimal();
            }
            return null;
        });

        CountDownLatch writeLatch = new CountDownLatch(3);
        AtomicInteger concurrentWrites = new AtomicInteger(0);
        AtomicInteger maxConcurrent = new AtomicInteger(0);

        when(writer.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            int current = concurrentWrites.incrementAndGet();
            maxConcurrent.updateAndGet(max -> Math.max(max, current));
            writeLatch.countDown();
            // Simulate slow I/O to allow concurrent writes to overlap
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            concurrentWrites.decrementAndGet();
            return CompletableFuture.completedFuture(null);
        });

        EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger);
        AtomicBoolean token = new AtomicBoolean(false);

        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception _) {
                // Expected during shutdown
            }
        });
        thread.start();

        writeLatch.await(5, TimeUnit.SECONDS);
        token.set(true);
        thread.join(2000);

        Assertions.assertTrue(maxConcurrent.get() >= 1, "Expected concurrent writes");
        exporter.close();
    }

    @Test
    @Timeout(10)
    void testWriterTaskHandlesInterruption() throws Exception {
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        when(reader.readNextEventLogItem(any())).thenReturn(TestDataGenerator.createMinimal());

        CountDownLatch writeLatch = new CountDownLatch(1);
        when(writer.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            writeLatch.countDown();
            return CompletableFuture.completedFuture(null);
        });

        EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger);
        AtomicBoolean token = new AtomicBoolean(false);

        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception _) {
                // Expected during shutdown
            }
        });
        thread.start();

        writeLatch.await(5, TimeUnit.SECONDS);
        token.set(true);
        thread.join(3000);

        verify(writer, atLeastOnce()).writeEventLogDataAsync(any());
        exporter.close();
    }

    @Test
    @Timeout(10)
    void testWriterTaskDrainsAfterCancellation() throws Exception {
        int totalItems = 15;
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        CountDownLatch allItemsRead = setupReaderWithNItems(totalItems);

        AtomicInteger totalWritten = new AtomicInteger(0);
        when(writer.writeEventLogDataAsync(any())).thenAnswer(invocation -> {
            List<?> batch = invocation.getArgument(0);
            totalWritten.addAndGet(batch.size());
            return CompletableFuture.completedFuture(null);
        });

        try (EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger)) {
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startExporterInBackground(exporter, token);

            Assertions.assertTrue(allItemsRead.await(5, TimeUnit.SECONDS), "All items should be read within timeout");
            token.set(true);

            // Wait for drain to complete instead of relying on Thread#join timing.
            await().atMost(5, SECONDS)
                    .pollInterval(10, MILLISECONDS)
                    .untilAsserted(() -> Assertions.assertEquals(totalItems, totalWritten.get(),
                            "All items must be written including drained ones"));
            await().atMost(2, SECONDS).until(() -> !thread.isAlive());
        }
    }

    @Test
    @Timeout(10)
    void testShutdownDrainsRemainingQueueItems() throws Exception {
        int totalItems = 25;
        when(settings.getPortion()).thenReturn(10);
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        CountDownLatch allItemsRead = setupReaderWithNItems(totalItems);

        AtomicInteger totalWritten = new AtomicInteger(0);
        CountDownLatch firstBatchStarted = new CountDownLatch(1);
        when(writer.writeEventLogDataAsync(any())).thenAnswer(invocation -> {
            firstBatchStarted.countDown();
            List<?> batch = invocation.getArgument(0);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
            totalWritten.addAndGet(batch.size());
            return CompletableFuture.completedFuture(null);
        });

        try (EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger)) {
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startExporterInBackground(exporter, token);

            Assertions.assertTrue(allItemsRead.await(5, TimeUnit.SECONDS), "All items should be read within timeout");
            Assertions.assertTrue(firstBatchStarted.await(5, TimeUnit.SECONDS), "First batch should start within timeout");
            token.set(true);

            // Wait for drain to complete instead of relying on Thread#join timing.
            await().atMost(5, SECONDS)
                    .pollInterval(10, MILLISECONDS)
                    .untilAsserted(() -> Assertions.assertEquals(totalItems, totalWritten.get(),
                            "All items must be written after drain"));
            await().atMost(2, SECONDS).until(() -> !thread.isAlive());
        }
    }

    @Test
    @Timeout(10)
    void testConcurrentWritersAllDrainOnShutdown() throws Exception {
        int totalItems = 60;
        when(settings.getWritingMaxDop()).thenReturn(3);
        when(settings.getPortion()).thenReturn(10);
        when(settings.getCollectedFactor()).thenReturn(3);
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        CountDownLatch allItemsRead = setupReaderWithNItems(totalItems);

        AtomicInteger totalWritten = new AtomicInteger(0);
        when(writer.writeEventLogDataAsync(any())).thenAnswer(invocation -> {
            List<?> batch = invocation.getArgument(0);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(30));
            totalWritten.addAndGet(batch.size());
            return CompletableFuture.completedFuture(null);
        });

        try (EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger)) {
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startExporterInBackground(exporter, token);

            Assertions.assertTrue(allItemsRead.await(5, TimeUnit.SECONDS), "All items should be read within timeout");
            token.set(true);

            // Concurrent writers — wait for cumulative drain instead of Thread#join racing
            // with the third writer's last batch.
            await().atMost(5, SECONDS)
                    .pollInterval(10, MILLISECONDS)
                    .untilAsserted(() -> Assertions.assertEquals(totalItems, totalWritten.get(),
                            "All items must be written across concurrent writers after drain"));
            await().atMost(2, SECONDS).until(() -> !thread.isAlive());
        }
    }

    @Test
    @Timeout(15) // gracefulTimeout(1s) + forceTimeout(1s) + verification margin
    void testShutdownMetricsRecordLostItemsOnTimeout() throws Exception {
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(1);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(1);
        when(settings.getPortion()).thenReturn(5);
        when(settings.getCollectedFactor()).thenReturn(4);
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        int totalItems = 20;
        AtomicInteger readCount = new AtomicInteger(0);
        CountDownLatch allItemsRead = new CountDownLatch(1);

        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            int count = readCount.incrementAndGet();
            if (count <= totalItems) {
                if (count == totalItems) {
                    allItemsRead.countDown();
                }
                return TestDataGenerator.createMinimal();
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
            return null;
        });

        CountDownLatch writerBlocked = new CountDownLatch(1);
        // Never-completing future: simulates a hung writer to force shutdown timeout and lost items
        when(writer.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            writerBlocked.countDown();
            return new CompletableFuture<>();
        });

        var registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        try (EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger, metrics)) {
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startExporterInBackground(exporter, token);

            Assertions.assertTrue(allItemsRead.await(5, TimeUnit.SECONDS), "All items should be read within timeout");
            Assertions.assertTrue(writerBlocked.await(5, TimeUnit.SECONDS), "Writer should be blocked within timeout");

            long startNanos = System.nanoTime();
            token.set(true);
            thread.join(5000);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            // The hung writer never returns, so every read event is lost — counted once each, not
            // once per drain thread plus once by the shutdown sweep.
            Assertions.assertEquals((long) totalItems, counterTotal(registry, "onec.log.events.lost"),
                    "every read event must be counted lost exactly once");
            Assertions.assertTrue(elapsedMs < 6_000,
                    "shutdown must fit graceful(1s) + force(1s) + margin, took " + elapsedMs + "ms");
        }
    }

    /** Sums all counters registered under {@code name}, regardless of tags. */
    private static long counterTotal(SimpleMeterRegistry registry, String name) {
        return (long) registry.find(name).counters().stream()
                .mapToDouble(Counter::count)
                .sum();
    }

    @Test
    @Timeout(10)
    void testWriterTaskRecordsMetricsOnSuccess() throws Exception {
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);

        var item = TestDataGenerator.createMinimal();
        AtomicInteger readCount = new AtomicInteger(0);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            if (readCount.incrementAndGet() <= 1) {
                return item;
            }
            return null;
        });

        CountDownLatch writeLatch = new CountDownLatch(1);
        when(writer.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            writeLatch.countDown();
            return CompletableFuture.completedFuture(null);
        });

        ExportMetrics metrics = mock(ExportMetrics.class);
        EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger, metrics);
        AtomicBoolean token = new AtomicBoolean(false);

        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception _) {
                // Expected during shutdown
            }
        });
        thread.start();

        writeLatch.await(5, TimeUnit.SECONDS);
        token.set(true);
        thread.join(2000);

        verify(metrics, atLeastOnce()).recordExport(anyString(), anyInt(), anyLong());
        exporter.close();
    }

    @Test
    @Timeout(10)
    void testRecoveryWhenCursorFileNotFound() throws Exception {
        assertRotationFallback(new LogFileNotFoundException("Cannot find lgp file by path /logs/20251222000000.lgp",
                Path.of("/logs", "20251222000000.lgp")));
    }

    /** An exception that names no file — from a third-party reader factory, say — still counts as a rotation. */
    @Test
    @Timeout(10)
    void testRecoveryWhenAnUnnamedFileIsNotFound() throws Exception {
        assertRotationFallback(new LogFileNotFoundException("Cannot find lgp file"));
    }

    /**
     * A missing {@code .lgf} is no rotation of the cursor's file: resetting the cursor would export the log again
     * from its start. The exception goes on, and the session fails on it (#153). Red before: the reader was
     * created again from the start of the log under a WARN about a rotation that never happened.
     */
    @Test
    @Timeout(10)
    void testMissingLgfIsNotTakenForARotation() {
        var position = new EventLogPosition("20251222000000.lgp", 100, 50, 42);
        when(positionReader.readEventLogPositionAsync())
                .thenReturn(CompletableFuture.completedFuture(position));
        var missingLgf = new LogFileNotFoundException("Cannot find \"1Cv8.lgf\" at path: /logs/1Cv8.lgf",
                Path.of("/logs", "1Cv8.lgf"));
        when(readerFactory.createReader(settings, position)).thenThrow(missingLgf);

        try (EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger)) {
            var thrown = Assertions.assertThrows(LogFileNotFoundException.class,
                    () -> exporter.start(new AtomicBoolean(false)));
            Assertions.assertSame(missingLgf, thrown);
        }

        verify(readerFactory, never()).createReader(settings, null);
        verify(logger, never()).warn(contains("no longer exists"), any(Object.class));
    }

    private void assertRotationFallback(LogFileNotFoundException missingCursorFile) throws Exception {
        var position = new EventLogPosition("20251222000000.lgp", 100, 50, 42);
        when(positionReader.readEventLogPositionAsync())
                .thenReturn(CompletableFuture.completedFuture(position));

        when(readerFactory.createReader(settings, position)).thenThrow(missingCursorFile);
        when(readerFactory.createReader(settings, null)).thenReturn(reader);

        var item = TestDataGenerator.createMinimal();
        when(reader.readNextEventLogItem(any())).thenReturn(item).thenReturn(null);

        CountDownLatch writeLatch = new CountDownLatch(1);
        when(writer.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            writeLatch.countDown();
            return CompletableFuture.completedFuture(null);
        });

        try (EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger)) {
            AtomicBoolean token = new AtomicBoolean(false);
            Thread thread = startExporterInBackground(exporter, token);

            writeLatch.await(5, TimeUnit.SECONDS);
            token.set(true);
            thread.join(2000);
        }

        verify(readerFactory).createReader(settings, position);
        verify(readerFactory).createReader(settings, null);
        verify(logger).warn(contains("no longer exists"), eq("20251222000000.lgp"));
    }

    @Test
    void testConstructorInitializesMetricsForDestination() {
        ExportMetrics metrics = mock(ExportMetrics.class);
        try (var _ = new EventLogExporter(settings, writer, positionReader, readerFactory, logger, metrics)) {
            verify(metrics).initializeForDestination(anyString());
        }
    }

    @Test
    void testLogFileNotFoundWithoutPositionPropagates() {
        when(positionReader.readEventLogPositionAsync())
                .thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(settings, null))
                .thenThrow(new LogFileNotFoundException("No lgp files found"));

        try (EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger)) {
            AtomicBoolean token = new AtomicBoolean(false);
            Assertions.assertThrows(LogFileNotFoundException.class, () -> exporter.start(token));
        }
    }

    @Test
    @Timeout(15)
    void testWatermarkPersistedMonotonicallyWithConcurrentWriters() throws Exception {
        int totalItems = 100;
        when(settings.getWritingMaxDop()).thenReturn(3);
        when(settings.getPortion()).thenReturn(5);

        EventLogWriter positionAwareWriter = mock(EventLogWriter.class,
                withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);
        setupReaderWithIncreasingIds(totalItems);

        // Shuffle batch completion order so the gap-free watermark actually reorders.
        when(positionAwareWriter.writeEventLogDataAsync(any())).thenAnswer(inv -> {
            List<?> batch = inv.getArgument(0);
            LockSupport.parkNanos(MILLISECONDS.toNanos((batch.hashCode() & 0x0F) + 1L));
            return CompletableFuture.completedFuture(null);
        });
        List<Long> savedIds = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(((EventLogPositionWriter) positionAwareWriter).saveEventLogPositionAsync(any()))
                .thenAnswer(inv -> {
                    EventLogPosition p = inv.getArgument(0);
                    savedIds.add(p.getId());
                    // Widen the in-flight save window so a stale offer has somewhere to land
                    // (GitLab #48): with an already-completed future the window is ~0 and the race
                    // only shows under full-suite load. This is a stress test, not the regression
                    // guard — that is CursorWatermarkPersisterTest#rejectsStaleOfferArrivingWhile-
                    // NewerSaveIsInFlight. savedIds.add stays in the synchronous part so it records
                    // submission order; the persister is single-flight, so submission order equals
                    // completion order and the strictly-increasing assertion keeps its meaning.
                    return CompletableFuture.runAsync(() -> LockSupport.parkNanos(MILLISECONDS.toNanos(2)));
                });

        EventLogExporter exporter = new EventLogExporter(
                settings, positionAwareWriter, positionReader, readerFactory, logger);
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startExporterInBackground(exporter, token);

        await().atMost(10, SECONDS).until(() ->
                !savedIds.isEmpty() && savedIds.get(savedIds.size() - 1) == totalItems);
        token.set(true);
        thread.join(5000);
        exporter.close();

        // The persister coalesces, so not every advance is saved — but what is saved must be
        // strictly increasing (no rollback, no overtaking of the confirmed prefix).
        for (int i = 1; i < savedIds.size(); i++) {
            Assertions.assertTrue(savedIds.get(i) > savedIds.get(i - 1),
                    "Persisted watermark ids must be strictly increasing: " + savedIds);
        }
        Assertions.assertEquals(totalItems, savedIds.get(savedIds.size() - 1),
                "Final persisted watermark must be the last item id");
    }

    @Test
    @Timeout(15)
    void testSpillWithoutFileAdvancesWatermarkAndCountsLoss() throws Exception {
        // A SPILLED outcome carrying no spill file cannot be registered with the coordinator, so replay
        // can never resolve its sequence. The watermark must still advance — CursorWatermarkTracker
        // requires every claimed sequence to be confirmed exactly once, and skipping the confirmation
        // would stall the contiguous prefix for the entire session, not just this batch. The data is
        // unrecoverable, so it is accounted as loss rather than confirmed silently.
        int totalItems = 10;
        when(settings.getWritingMaxDop()).thenReturn(1);
        when(settings.getPortion()).thenReturn(5);

        EventLogWriter spillingWriter = mock(EventLogWriter.class,
                withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);
        setupReaderWithIncreasingIds(totalItems);

        when(spillingWriter.writeEventLogDataAsync(any())).thenAnswer(inv -> {
            List<?> batch = inv.getArgument(0);
            return CompletableFuture.failedFuture(new SpilledToBufferException(
                    batch.size(), new RuntimeException("storage down"), null));
        });
        List<Long> savedIds = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(((EventLogPositionWriter) spillingWriter).saveEventLogPositionAsync(any()))
                .thenAnswer(inv -> {
                    savedIds.add(((EventLogPosition) inv.getArgument(0)).getId());
                    return CompletableFuture.completedFuture(null);
                });

        var registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);
        EventLogExporter exporter = new EventLogExporter(
                settings, spillingWriter, positionReader, readerFactory, logger, metrics);
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startExporterInBackground(exporter, token);

        await().atMost(10, SECONDS).until(() ->
                !savedIds.isEmpty() && savedIds.get(savedIds.size() - 1) == totalItems);
        token.set(true);
        thread.join(5000);
        exporter.close();

        Assertions.assertEquals(totalItems, savedIds.get(savedIds.size() - 1),
                "watermark must advance: holding an unregistrable sequence freezes the cursor forever");
        Assertions.assertEquals(totalItems, counterTotal(registry, "onec.log.events.lost"),
                "an unregistrable spill is unrecoverable and must be accounted, not confirmed silently");
    }

    @Test
    @Timeout(15)
    void testWatermarkAdvancesWhenAllBatchesSpill() throws Exception {
        int totalItems = 20;
        when(settings.getWritingMaxDop()).thenReturn(2);
        when(settings.getPortion()).thenReturn(5);

        EventLogWriter spillingWriter = mock(EventLogWriter.class,
                withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);
        setupReaderWithIncreasingIds(totalItems);

        // Every batch lands in the disk spill buffer: durable, so the watermark must advance.
        when(spillingWriter.writeEventLogDataAsync(any())).thenAnswer(inv -> {
            List<?> batch = inv.getArgument(0);
            return CompletableFuture.failedFuture(
                    new SpilledToBufferException(batch.size(), new RuntimeException("storage down"),
                            Path.of("spill-durable.jsonl")));
        });
        List<Long> savedIds = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(((EventLogPositionWriter) spillingWriter).saveEventLogPositionAsync(any()))
                .thenAnswer(inv -> {
                    EventLogPosition p = inv.getArgument(0);
                    savedIds.add(p.getId());
                    return CompletableFuture.completedFuture(null);
                });

        EventLogExporter exporter = new EventLogExporter(
                settings, spillingWriter, positionReader, readerFactory, logger);
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startExporterInBackground(exporter, token);

        await().atMost(10, SECONDS).until(() ->
                !savedIds.isEmpty() && savedIds.get(savedIds.size() - 1) == totalItems);
        token.set(true);
        thread.join(5000);
        exporter.close();

        Assertions.assertEquals(totalItems, savedIds.get(savedIds.size() - 1),
                "Spilled batches are durably handled and must advance the cursor watermark");
    }

    @Test
    @Timeout(15)
    void testNoWatermarkPersistenceForPlainWriter() throws Exception {
        // writer mock does NOT implement EventLogPositionWriter: the exporter must run
        // normally and simply skip cursor persistence (wiring via instanceof in constructor).
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);
        CountDownLatch allRead = setupReaderWithNItems(10);
        when(writer.writeEventLogDataAsync(any())).thenReturn(CompletableFuture.completedFuture(null));

        EventLogExporter exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger);
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = startExporterInBackground(exporter, token);

        Assertions.assertTrue(allRead.await(5, TimeUnit.SECONDS));
        await().atMost(5, SECONDS).untilAsserted(() ->
                verify(writer, atLeastOnce()).writeEventLogDataAsync(any()));
        token.set(true);
        thread.join(5000);
        exporter.close();

        verify(logger).warn(contains("does not support explicit cursor persistence"), (Object) any());
    }

    private void setupReaderWithIncreasingIds(int totalItems) {
        AtomicInteger readCount = new AtomicInteger(0);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            int count = readCount.incrementAndGet();
            if (count <= totalItems) {
                return TestDataGenerator.builder()
                        .id(count)
                        .endPosition(count * 10L)
                        .lgfEndPosition(count)
                        .build();
            }
            return null;
        });
    }

    private Thread startExporterInBackground(EventLogExporter exporter, AtomicBoolean token) {
        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception _) {
                // Expected during shutdown
            }
        });
        thread.start();
        return thread;
    }

    /**
     * Стабит читателя на {@code totalItems} элементов и возвращает защёлку, которая опускается,
     * когда последний из них <em>уже поставлен в очередь</em> экспортёра.
     *
     * <p>Момент важен для тестов, которые сразу после защёлки просят отмену. Считать выдачу
     * последнего элемента нельзя: между «читатель вернул элемент» и «элемент в очереди» лежит
     * {@code dispatchReadItem}, и отмена, пришедшая в это окно, отправляет элемент в
     * {@code queue.offer} по cancel-ветке — а при полной очереди (здесь ёмкость
     * {@code portion × collectedFactor} меньше числа элементов) он отбрасывается как
     * {@code DISCARD_REASON_QUEUE_FULL_ON_CANCEL}. Отсюда классический «минус ровно один».
     * Защёлка опускается на <em>запросе следующего</em> элемента: продюсер обращается к читателю
     * снова только после {@code dispatchReadItem}, а {@code enqueueBlocking} держит его до
     * успешного {@code offer}, поэтому N+1-й вызов — доказательство того, что N-й элемент в очереди.
     *
     * <p>По исчерпании элементов бросается {@link EventLogReaderTimeoutException}, а не
     * возвращается {@code null}: именно так ведёт себя продовый читатель в live-режиме
     * ({@code EventLogFileReader.waitForLiveUpdates}). С {@code null} экспортёр не считает себя
     * догнавшим хвост (мок-настройки дают {@code isLoadArchive() == false}), не делает
     * {@code pauseIfIdle} и до конца теста крутит горячий цикл на моке, копя вызовы в
     * invocation container Mockito — что само по себе дестабилизирует тайминги.
     */
    private CountDownLatch setupReaderWithNItems(int totalItems) {
        AtomicInteger readCount = new AtomicInteger(0);
        CountDownLatch allItemsRead = new CountDownLatch(1);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            int count = readCount.incrementAndGet();
            if (count > totalItems) {
                allItemsRead.countDown();
                throw new EventLogReaderTimeoutException("no more events");
            }
            return TestDataGenerator.createMinimal();
        });
        return allItemsRead;
    }
}
