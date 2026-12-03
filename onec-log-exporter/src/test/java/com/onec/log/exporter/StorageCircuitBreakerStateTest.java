package com.onec.log.exporter;

import com.onec.log.exporter.alloy.AlloyStorage;
import com.onec.log.exporter.circuitbreaker.CircuitBreakerOwner;
import com.onec.log.exporter.clickhouse.ClickHouseStorage;
import com.onec.log.exporter.elasticsearch.ElasticSearchStorage;
import com.onec.log.exporter.logstash.LogstashStorage;
import com.onec.log.exporter.loki.LokiStorage;
import com.onec.log.exporter.opensearch.OpenSearchStorage;
import com.onec.log.exporter.victorialogs.VictoriaLogsStorage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The storages report their breaker's state through {@link CircuitBreakerOwner}, whose default method
 * gives the probe state, not the raw one — what keeps an idle exporter's buffer replayed (issue #112).
 * {@code CircuitBreakerTest#ownerReportsProbeState} pins that default method, and it covers a storage
 * only while the storage does not report the state by itself — each did, the raw state, before
 * issue #112.
 */
class StorageCircuitBreakerStateTest {

    /**
     * {@code getMethod} returns the most specific implementation, so an override anywhere in a
     * storage's hierarchy shows up here.
     */
    @ParameterizedTest
    @ValueSource(classes = {ClickHouseStorage.class, ElasticSearchStorage.class, OpenSearchStorage.class,
            LogstashStorage.class, LokiStorage.class, AlloyStorage.class, VictoriaLogsStorage.class})
    @DisplayName("Хранилище отдаёт состояние breaker только через CircuitBreakerOwner")
    void storageReportsStateThroughOwner(Class<?> storage) throws NoSuchMethodException {
        assertTrue(CircuitBreakerOwner.class.isAssignableFrom(storage));
        assertEquals(CircuitBreakerOwner.class,
                storage.getMethod("getCircuitBreakerState").getDeclaringClass());
    }
}
