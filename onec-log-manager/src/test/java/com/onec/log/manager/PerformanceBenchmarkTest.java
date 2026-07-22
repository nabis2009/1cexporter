package com.onec.log.manager;

import com.onec.log.converter.ConverterMetrics;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogReader;
import com.onec.log.core.EventLogWriter;
import com.onec.log.exporter.EventLogExporter;
import com.onec.log.manager.reader.EventLogFileReader;
import com.onec.log.manager.reader.EventLogReaderAdapter;
import com.onec.log.manager.reader.EventLogReaderSettings;
import com.onec.log.model.EventLogItem;
import com.onec.log.parser.reader.ParserMetrics;
import com.onec.log.testkit.MockLogFileGenerator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Performance benchmark for the 1C event log parse → convert → export pipeline.
 *
 * <p>Run with real logs:
 * <pre>
 * ./mvnw test -Dtest=PerformanceBenchmarkTest -pl onec-log-manager -am \
 *     -Dgroups=perf -Dperf.lgp.dir=/path/to/1Cv8Log
 * </pre>
 *
 * <p>Run with synthetic data (fallback):
 * <pre>
 * ./mvnw test -Dtest=PerformanceBenchmarkTest -pl onec-log-manager -am -Dgroups=perf
 * </pre>
 *
 * <p>System properties:
 * <ul>
 *   <li>{@code perf.lgp.dir} — path to directory with .lgp/.lgf files (real 1C logs)</li>
 *   <li>{@code perf.event.limit} — max events to read (default: 0 = all events)</li>
 *   <li>{@code perf.synthetic.count} — events to generate in synthetic mode (default: 100000)</li>
 * </ul>
 */
@Tag("perf")
class PerformanceBenchmarkTest {

    private static final Logger log = LoggerFactory.getLogger(PerformanceBenchmarkTest.class);
    private static final int DEFAULT_SYNTHETIC_COUNT = 100_000;

    @TempDir
    Path tempDir;

    @Test
    void benchmarkReadConvertPipeline() throws Exception {
        Path logDir = resolveLogDirectory();
        int eventLimit = Integer.getInteger("perf.event.limit", 0);

        log.info("=== Parse + Convert Benchmark ===");
        log.info("Log directory: {}", logDir);
        log.info("Event limit: {}", eventLimit > 0 ? eventLimit : "unlimited");

        var registry = new SimpleMeterRegistry();
        var parserMetrics = new BenchmarkParserMetrics(registry);
        var converterMetrics = new BenchmarkConverterMetrics(registry);

        var settings = new EventLogReaderSettings();
        settings.setLogFolder(logDir.toString());
        settings.setLiveMode(false);
        settings.setReferenceResolutionTimeoutSec(5);
        settings.setTimeZone(ZoneId.of("Europe/Moscow"));

        long eventCount;
        long elapsedNanos;

        try (var reader = new EventLogFileReader(settings, null, parserMetrics, converterMetrics, null)) {
            long start = System.nanoTime();
            eventCount = readAllEvents(reader, eventLimit);
            elapsedNanos = System.nanoTime() - start;
        }

        printReadConvertResults(eventCount, elapsedNanos, registry);
        assertTrue(eventCount > 0, "Expected at least one event to be read");
    }

    @Test
    void benchmarkFullPipeline() throws Exception {
        Path logDir = resolveLogDirectory();
        int eventLimit = Integer.getInteger("perf.event.limit", 0);

        log.info("=== Full Pipeline Benchmark (parse → convert → queue → write) ===");
        log.info("Log directory: {}", logDir);

        record PipelineConfig(int portion, int writingMaxDop, int collectedFactor) {
            @Override
            public String toString() {
                return "portion=%d, dop=%d, factor=%d".formatted(portion, writingMaxDop, collectedFactor);
            }
        }

        var configs = List.of(
                new PipelineConfig(1000, 1, 2),
                new PipelineConfig(1000, 2, 2),
                new PipelineConfig(5000, 1, 2),
                new PipelineConfig(5000, 2, 4)
        );

        log.info("");
        log.info("{}", String.format("%-40s %12s %12s %12s", "Configuration", "Events", "Duration", "Events/sec"));
        log.info("{}", "-".repeat(80));

        long totalEventsProcessed = 0;
        for (var config : configs) {
            var countingWriter = new CountingWriter();

            var settings = new EventLogExporterSettings();
            settings.setLogFolder(logDir.toString());
            settings.setLoadArchive(true);
            settings.setPortion(config.portion());
            settings.setWritingMaxDop(config.writingMaxDop());
            settings.setCollectedFactor(config.collectedFactor());
            settings.setReadingTimeout(2);
            settings.setIdlePauseMs(20);
            settings.setTimeZone(ZoneId.of("Europe/Moscow"));
            settings.setReferenceResolutionTimeoutSec(5);

            EventLogReader reader = new EventLogReaderAdapter(settings, null);

            var cancelToken = new AtomicBoolean(false);
            long start = System.nanoTime();

            try (var exporter = new EventLogExporter(settings, countingWriter, reader,
                    LoggerFactory.getLogger("benchmark"))) {
                Thread exportThread = Thread.ofVirtual().name("benchmark-export").start(() -> {
                    try {
                        exporter.start(cancelToken);
                    } catch (Exception e) {
                        log.error("Export error", e);
                    }
                });

                long lastCount = 0;
                int idleChecks = 0;
                while (idleChecks < 10) {
                    Thread.sleep(500);
                    long current = countingWriter.count();
                    if (eventLimit > 0 && current >= eventLimit) {
                        break;
                    }
                    if (current == lastCount && current > 0) {
                        idleChecks++;
                    } else {
                        idleChecks = 0;
                    }
                    lastCount = current;
                }

                cancelToken.set(true);
                exportThread.join(10_000);
            }

            long elapsedNanos = System.nanoTime() - start;
            long count = countingWriter.count();
            totalEventsProcessed += count;
            double eventsPerSec = count / (elapsedNanos / 1_000_000_000.0);
            String duration = formatDuration(elapsedNanos);

            log.info("{}", String.format("%-40s %,12d %12s %,.0f", config, count, duration, eventsPerSec));
        }

        assertTrue(totalEventsProcessed > 0, "Full pipeline should process at least one event across all configs");
    }

    private Path resolveLogDirectory() throws Exception {
        String lgpDir = System.getProperty("perf.lgp.dir");
        if (lgpDir != null && Files.isDirectory(Path.of(lgpDir))) {
            return Path.of(lgpDir);
        }
        return generateSyntheticData();
    }

    private Path generateSyntheticData() throws Exception {
        int count = Integer.getInteger("perf.synthetic.count", DEFAULT_SYNTHETIC_COUNT);
        log.info("No real logs specified (set -Dperf.lgp.dir=...). Generating {} synthetic events.", count);

        Path lgpFile = tempDir.resolve("20250101000000.lgp");
        MockLogFileGenerator.generateLgpFile(lgpFile, count);

        Path lgfFile = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfFile, generateMinimalLgf());

        return tempDir;
    }

    private static String generateMinimalLgf() {
        return """
                {1,
                {2,1,"user1","00000000-0000-0000-0000-000000000001"},
                {3,1,"DESKTOP-01"},
                {4,1,"1CV8"},
                {5,1,"_$Session$_.Start"},
                {6,1,"Metadata","00000000-0000-0000-0000-000000000002"},
                {7,1,"server01"},
                {8,1,"1541"},
                {9,1,"1560"}
                }
                """;
    }

    private long readAllEvents(EventLogFileReader reader, int limit) {
        long count = 0;
        while (reader.readNextEventLogItem(CancellationToken.NONE) != null) {
            count++;
            if (limit > 0 && count >= limit) break;
            if (count % 100_000 == 0) {
                log.info("  Read {} events...", count);
            }
        }
        return count;
    }

    private void printReadConvertResults(long eventCount, long elapsedNanos, MeterRegistry registry) {
        double elapsedSec = elapsedNanos / 1_000_000_000.0;
        double eventsPerSec = eventCount / elapsedSec;

        log.info("");
        log.info("Results:");
        log.info("  Events read:    {}", String.format("%,d", eventCount));
        log.info("  Duration:       {}", formatDuration(elapsedNanos));
        log.info("  Throughput:     {} events/sec", String.format("%,.0f", eventsPerSec));

        Timer converterDuration = registry.find("onec.log.converter.duration").timer();
        if (converterDuration != null && converterDuration.count() > 0) {
            log.info("");
            log.info("Converter metrics:");
            log.info("  converter.duration mean:  {} ms",
                    String.format("%.2f", converterDuration.mean(TimeUnit.MILLISECONDS)));
            log.info("  converter.duration max:   {} ms",
                    String.format("%.2f", converterDuration.max(TimeUnit.MILLISECONDS)));
            log.info("  converter.duration count: {}",
                    String.format("%,d", converterDuration.count()));
        }

        Counter timeoutCounter = registry.find("onec.log.converter.reference.timeout").counter();
        if (timeoutCounter != null && timeoutCounter.count() > 0) {
            log.info("  reference.timeout:  {}", String.format("%.0f", timeoutCounter.count()));
        }

        Counter failureCounter = registry.find("onec.log.converter.failures").counter();
        if (failureCounter != null && failureCounter.count() > 0) {
            log.info("  converter.failures: {}", String.format("%.0f", failureCounter.count()));
        }

        Timer parseDuration = registry.find("onec.log.parser.parse.duration").timer();
        if (parseDuration != null && parseDuration.count() > 0) {
            log.info("");
            log.info("Parser metrics:");
            log.info("  parse.duration mean: {} ms",
                    String.format("%.2f", parseDuration.mean(TimeUnit.MILLISECONDS)));
            log.info("  parse.duration max:  {} ms",
                    String.format("%.2f", parseDuration.max(TimeUnit.MILLISECONDS)));
        }

        Timer lockWait = registry.find("onec.log.reader.lock.wait").timer();
        if (lockWait != null && lockWait.count() > 0) {
            log.info("  lock.wait count: {}", String.format("%,d", lockWait.count()));
            log.info("  lock.wait mean:  {} ms",
                    String.format("%.2f", lockWait.mean(TimeUnit.MILLISECONDS)));
            log.info("  lock.wait max:   {} ms",
                    String.format("%.2f", lockWait.max(TimeUnit.MILLISECONDS)));
        }
    }

    private static String formatDuration(long nanos) {
        Duration d = Duration.ofNanos(nanos);
        if (d.toMinutes() > 0) {
            return "%dm %ds".formatted(d.toMinutes(), d.toSecondsPart());
        }
        return "%.1fs".formatted(nanos / 1_000_000_000.0);
    }

    private static class CountingWriter implements EventLogWriter {
        private final AtomicLong counter = new AtomicLong();

        @Override
        public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
            counter.addAndGet(entities.size());
            return CompletableFuture.completedFuture(null);
        }

        long count() { return counter.get(); }

        @Override
        public void close() {
            // No-op: in-memory counting writer holds no resources to release.
        }
    }

    static class BenchmarkParserMetrics implements ParserMetrics {
        private final MeterRegistry registry;

        BenchmarkParserMetrics(MeterRegistry registry) {
            this.registry = registry;
        }

        @Override
        public void recordEventParsed(String lgpFileName, long durationMs) {
            Counter.builder("onec.log.parser.events.parsed")
                    .tag("file", lgpFileName).register(registry).increment();
            Timer.builder("onec.log.parser.parse.duration")
                    .tag("file", lgpFileName).register(registry)
                    .record(durationMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public void recordEventSkipped(String lgpFileName) {
            Counter.builder("onec.log.parser.events.skipped")
                    .tag("file", lgpFileName).register(registry).increment();
        }

        @Override
        public void recordLockWait(String lgpFileName, long waitMs) {
            Timer.builder("onec.log.reader.lock.wait")
                    .tag("file", lgpFileName).register(registry)
                    .record(waitMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public void registerCacheGauges(String lgfPath, Supplier<Number> hitRate,
                                         Supplier<Number> size, Supplier<Number> evictions) {
            // no-op for benchmark
        }
    }

    static class BenchmarkConverterMetrics implements ConverterMetrics {
        private final MeterRegistry registry;

        BenchmarkConverterMetrics(MeterRegistry registry) {
            this.registry = registry;
        }

        @Override
        public void recordConversionDuration(String fileName, long durationMs) {
            Timer.builder("onec.log.converter.duration")
                    .tag("file", fileName).register(registry)
                    .record(durationMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public void recordReferenceTimeout(String fileName) {
            Counter.builder("onec.log.converter.reference.timeout")
                    .tag("file", fileName).register(registry).increment();
        }

        @Override
        public void recordConversionFailure(String fileName) {
            Counter.builder("onec.log.converter.failures")
                    .tag("file", fileName).register(registry).increment();
        }
    }
}
