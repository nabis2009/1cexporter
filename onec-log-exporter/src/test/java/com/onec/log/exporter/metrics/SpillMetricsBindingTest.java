package com.onec.log.exporter.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@DisplayName("ExportMetrics — spill observability")
class SpillMetricsBindingTest {

    @Test
    @DisplayName("recordSpillBufferFull регистрирует counter onec.log.spill.buffer.full")
    void bufferFull() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordSpillBufferFull("clickhouse");
        metrics.recordSpillBufferFull("clickhouse");

        Counter counter = registry.find("onec.log.spill.buffer.full")
                .tag("destination", "clickhouse")
                .counter();
        assertNotNull(counter);
        assertEquals(2.0, counter.count());
    }

    @Test
    @DisplayName("recordSpillEvicted регистрирует counters по причинам ttl/size")
    void evictedByReason() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordSpillEvicted("loki", 3, 5);

        Counter ttl = registry.find("onec.log.spill.evicted.files")
                .tag("destination", "loki").tag("reason", "ttl").counter();
        Counter size = registry.find("onec.log.spill.evicted.files")
                .tag("destination", "loki").tag("reason", "size").counter();
        assertNotNull(ttl);
        assertNotNull(size);
        assertEquals(3.0, ttl.count());
        assertEquals(5.0, size.count());
    }

    @Test
    @DisplayName("recordSpillEvicted пропускает ноль: counter не создаётся")
    void evictedZeroSkipped() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordSpillEvicted("alloy", 0, 0);

        assertEquals(0, registry.find("onec.log.spill.evicted.files").counters().size());
    }

    @Test
    @DisplayName("recordSpillReplayDuration регистрирует timer с процентилями")
    void replayDuration() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExportMetrics metrics = new ExportMetrics(registry);

        metrics.recordSpillReplayDuration("es", 100);
        metrics.recordSpillReplayDuration("es", 250);

        Timer timer = registry.find("onec.log.spill.replay.duration")
                .tag("destination", "es").timer();
        assertNotNull(timer);
        assertEquals(2, timer.count());
    }
}
