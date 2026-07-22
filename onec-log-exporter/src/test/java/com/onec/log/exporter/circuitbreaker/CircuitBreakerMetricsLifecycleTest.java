package com.onec.log.exporter.circuitbreaker;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("CircuitBreaker metrics lifecycle")
class CircuitBreakerMetricsLifecycleTest {

    @Test
    @DisplayName("close() должен удалить все зарегистрированные метрики из MeterRegistry")
    void shouldRemoveAllMetersOnClose() {
        MeterRegistry registry = new SimpleMeterRegistry();

        CircuitBreaker cb = CircuitBreaker.builder("lifecycle-test")
                .meterRegistry(registry)
                .build();

        List<Meter> cbMeters = registry.getMeters().stream()
                .filter(m -> "lifecycle-test".equals(m.getId().getTag("name")))
                .toList();
        assertFalse(cbMeters.isEmpty(), "CB must register at least one meter");

        cb.close();

        long remaining = registry.getMeters().stream()
                .filter(m -> "lifecycle-test".equals(m.getId().getTag("name")))
                .count();
        assertEquals(0, remaining, "All CB meters should be removed after close()");
    }

    @Test
    @DisplayName("close() без MeterRegistry должен быть no-op")
    void shouldBeNoopWhenNoRegistry() {
        CircuitBreaker cb = CircuitBreaker.builder("no-registry").build();
        assertDoesNotThrow(cb::close, "close() без MeterRegistry не должен бросать исключение");
    }

    @Test
    @DisplayName("close() повторный вызов не должен падать")
    void shouldBeIdempotent() {
        MeterRegistry registry = new SimpleMeterRegistry();
        CircuitBreaker cb = CircuitBreaker.builder("idempotent-test")
                .meterRegistry(registry)
                .build();

        cb.close();
        cb.close();

        long remaining = registry.getMeters().stream()
                .filter(m -> "idempotent-test".equals(m.getId().getTag("name")))
                .count();
        assertEquals(0, remaining);
    }

    @Test
    @DisplayName("Пересоздание CB с тем же именем не должно приводить к накоплению метрик")
    void shouldNotLeakOnReconnect() {
        MeterRegistry registry = new SimpleMeterRegistry();

        CircuitBreaker first = CircuitBreaker.builder("reconnect-test")
                .meterRegistry(registry)
                .build();
        long firstCount = registry.getMeters().stream()
                .filter(m -> "reconnect-test".equals(m.getId().getTag("name")))
                .count();

        first.close();

        CircuitBreaker second = CircuitBreaker.builder("reconnect-test")
                .meterRegistry(registry)
                .build();
        long secondCount = registry.getMeters().stream()
                .filter(m -> "reconnect-test".equals(m.getId().getTag("name")))
                .count();

        assertEquals(firstCount, secondCount, "Meter count must remain stable after reconnect");

        second.close();
        assertTrue(registry.getMeters().stream()
                .noneMatch(m -> "reconnect-test".equals(m.getId().getTag("name"))));
    }
}
