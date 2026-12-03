package com.onec.log.exporter;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogReader;
import com.onec.log.core.EventLogReaderFactory;
import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The bench of the tests where the session dies of a broken part — a writer thread
 * ({@link WriterThreadDeathTest}), the cursor persister ({@link CursorPersisterDeathTest}) or the
 * read ({@link ReadingErrorTest}): one writer, a queue of {@value #PORTION} × {@value #COLLECTED_FACTOR}
 * events, a reader that never runs dry, a mocked logger and real metrics. The storage is each test's own:
 * they script different calls.
 */
abstract class AbstractSessionDeathTest {

    protected static final int PORTION = 5;
    protected static final int COLLECTED_FACTOR = 2;
    protected static final String LINKAGE = "Could not initialize class com.example.Codec";

    @TempDir
    protected Path tempDir;

    protected EventLogExporterSettings settings;
    protected EventLogReader reader;
    protected EventLogReaderFactory readerFactory;
    protected Logger logger;
    protected SimpleMeterRegistry registry;
    protected ExportMetrics metrics;
    protected final AtomicInteger readCount = new AtomicInteger();

    @BeforeEach
    void setUpSession() throws Exception {
        settings = mock(EventLogExporterSettings.class);
        reader = mock(EventLogReader.class);
        readerFactory = mock(EventLogReaderFactory.class);
        logger = mock(Logger.class);
        registry = new SimpleMeterRegistry();
        metrics = new ExportMetrics(registry);

        when(settings.getLogFolder()).thenReturn(tempDir.toString());
        when(settings.getPortion()).thenReturn(PORTION);
        when(settings.getWritingMaxDop()).thenReturn(1);
        when(settings.getCollectedFactor()).thenReturn(COLLECTED_FACTOR);
        when(settings.getReadingTimeout()).thenReturn(1);
        when(settings.getRetryAttempts()).thenReturn(3);
        when(settings.getRetryBaseDelayMs()).thenReturn(1L);
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(1);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(1);
        when(settings.getIdlePauseMs()).thenReturn(50L);
        when(settings.getBusyLeaseMs()).thenReturn(100L);

        when(readerFactory.createReader(any(), any())).thenReturn(reader);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> item(readCount.incrementAndGet()));
    }

    protected <S extends EventLogWriter & EventLogPositionReader & EventLogPositionWriter> EventLogExporter exporter(
            S storage) {
        return new EventLogExporter(settings, storage, storage, readerFactory, logger, metrics);
    }

    /** Runs a session nobody stops and returns what it failed with; it has to end by itself. */
    protected static Throwable runToEnd(EventLogExporter exporter) throws Exception {
        var failure = new AtomicReference<Throwable>();
        Thread session = start(exporter, new AtomicBoolean(false), failure);
        session.join(15_000);
        assertFalse(session.isAlive(), "the session must end by itself");
        exporter.close();
        assertNotNull(failure.get(), "the session must fail");
        return failure.get();
    }

    protected static Thread start(EventLogExporter exporter, AtomicBoolean token,
                                  AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception e) {
                failure.set(e);
            }
        });
        thread.start();
        return thread;
    }

    protected List<Invocation> errorLines() {
        return errorLines(logger);
    }

    protected static List<Invocation> errorLines(Logger logger) {
        return Mockito.mockingDetails(logger).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("error"))
                .toList();
    }

    protected static EventLogItem item(int n) {
        return TestDataGenerator.builder().id(n).fileName("00000001.lgp")
                .endPosition(n * 10L).lgfEndPosition(n).build();
    }

    protected long discarded(String reason) {
        return (long) registry.find("onec.log.events.discarded").tag("reason", reason).counters().stream()
                .mapToDouble(Counter::count).sum();
    }

    protected long counterTotal(String name) {
        return (long) registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }
}
