package com.onec.log.exporter;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogPositionReader;
import com.onec.log.core.EventLogPositionWriter;
import com.onec.log.core.EventLogReader;
import com.onec.log.core.EventLogReaderFactory;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.ExportContext;
import com.onec.log.core.StorageType;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Pipeline tracing via Micrometer Observation (task 8.2.1). Verifies the exporter emits a session
 * observation and per-batch write observations, and that the write observation is parented to the session
 * via an EXPLICIT parent — which is what makes the trace context survive the producer→virtual writer-thread
 * handoff (N4): a thread-local-only propagation would lose it.
 */
class EventLogExporterTracingTest {

    private static final String WRITE = "onec.log.export.write";
    private static final String SESSION = "onec.log.export.session";

    @TempDir
    Path tempDir;

    private EventLogExporterSettings settings;
    private EventLogPositionReader positionReader;
    private EventLogReader reader;
    private EventLogReaderFactory readerFactory;
    private Logger logger;

    /** Records every started observation context (name + parent). */
    private static final class RecordingHandler implements ObservationHandler<Observation.Context> {
        final List<Observation.Context> started = new CopyOnWriteArrayList<>();
        @Override public boolean supportsContext(Observation.Context context) { return true; }
        @Override public void onStart(Observation.Context context) { started.add(context); }
    }

    @BeforeEach
    void setUp() {
        settings = mock(EventLogExporterSettings.class);
        positionReader = mock(EventLogPositionReader.class);
        reader = mock(EventLogReader.class);
        readerFactory = mock(EventLogReaderFactory.class);
        logger = mock(Logger.class);

        when(settings.getLogFolder()).thenReturn(tempDir.toString());
        when(settings.getPortion()).thenReturn(5);
        when(settings.getWritingMaxDop()).thenReturn(2);
        when(settings.getCollectedFactor()).thenReturn(2);
        when(settings.getReadingTimeout()).thenReturn(1);
        when(settings.getRetryAttempts()).thenReturn(1);
        when(settings.getRetryBaseDelayMs()).thenReturn(1L);
        when(settings.getShutdownGracefulTimeoutSec()).thenReturn(5);
        when(settings.getShutdownForceTimeoutSec()).thenReturn(1);
        when(settings.getIdlePauseMs()).thenReturn(50L);
        when(positionReader.readEventLogPositionAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(readerFactory.createReader(any(), any())).thenReturn(reader);
    }

    @Test
    @Timeout(20)
    void emitsSessionAndWriteObservationsWithExplicitParent() throws Exception {
        ObservationRegistry registry = ObservationRegistry.create();
        RecordingHandler handler = new RecordingHandler();
        registry.observationConfig().observationHandler(handler);

        int totalItems = 20;
        var savedIds = new CopyOnWriteArrayList<Long>();
        EventLogWriter writer = mock(EventLogWriter.class, withSettings().extraInterfaces(EventLogPositionWriter.class));
        when(writer.writeEventLogDataAsync(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(((EventLogPositionWriter) writer).saveEventLogPositionAsync(any())).thenAnswer(inv -> {
            savedIds.add(((com.onec.log.model.EventLogPosition) inv.getArgument(0)).getId());
            return CompletableFuture.completedFuture(null);
        });
        setupReader(totalItems);

        var exporter = new EventLogExporter(settings, writer, positionReader, readerFactory, logger, null,
                new ExportContext("exp-trace", "TestDB", "00000001.lgp", StorageType.CLICKHOUSE));
        exporter.setObservationRegistry(registry);
        AtomicBoolean token = new AtomicBoolean(false);
        Thread thread = new Thread(() -> {
            try {
                exporter.start(token);
            } catch (Exception _) {
                // expected on shutdown
            }
        });
        thread.start();
        await().atMost(10, SECONDS).until(() ->
                !savedIds.isEmpty() && savedIds.get(savedIds.size() - 1) == totalItems);
        token.set(true);
        thread.join(5000);
        exporter.close();

        Observation.Context write = handler.started.stream()
                .filter(c -> WRITE.equals(c.getName())).findFirst().orElse(null);
        assertNotNull(write, "a write observation must be recorded");
        assertTrue(handler.started.stream().anyMatch(c -> SESSION.equals(c.getName())),
                "a session observation must be recorded");
        assertNotNull(write.getParentObservation(), "write observation must have a parent");
        assertEquals(SESSION, write.getParentObservation().getContextView().getName(),
                "write observation must be parented to the session observation");
    }

    @Test
    @Timeout(10)
    void explicitParentSurvivesVirtualThreadHandoff() throws Exception {
        ObservationRegistry registry = ObservationRegistry.create();
        RecordingHandler handler = new RecordingHandler();
        registry.observationConfig().observationHandler(handler);

        Observation session = Observation.start(SESSION, registry);
        // Start the child on a DIFFERENT (virtual) thread, with the session as an explicit parent.
        Thread vt = Thread.ofVirtual().start(() -> {
            Observation child = Observation.createNotStarted(WRITE, registry)
                    .parentObservation(session)
                    .start();
            child.stop();
        });
        vt.join();
        session.stop();

        Observation.Context write = handler.started.stream()
                .filter(c -> WRITE.equals(c.getName())).findFirst().orElseThrow();
        assertNotNull(write.getParentObservation(),
                "explicit parent must survive the virtual-thread handoff");
        assertEquals(SESSION, write.getParentObservation().getContextView().getName());
    }

    private void setupReader(int totalItems) {
        AtomicInteger count = new AtomicInteger(0);
        when(reader.readNextEventLogItem(any())).thenAnswer(_ -> {
            int n = count.incrementAndGet();
            return n <= totalItems
                    ? com.onec.log.testkit.TestDataGenerator.builder().id(n).fileName("00000001.lgp")
                        .endPosition(n * 10L).lgfEndPosition(n).build()
                    : null;
        });
    }
}
