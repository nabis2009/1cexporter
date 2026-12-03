package com.onec.log.exporter.auth;

import com.onec.log.exporter.alloy.AlloyNode;
import com.onec.log.exporter.alloy.AlloyStorage;
import com.onec.log.exporter.alloy.AlloyStorageSettings;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.exporter.victorialogs.VictoriaLogsNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the {@code responseTimeout} → request-deadline rule (issue #32).
 *
 * <p>The field was documented in {@code CONFIGURATION.md} as a working knob for Loki, Alloy and
 * VictoriaLogs, but no code ever read it: the actual deadline came from {@code batchTimeout}. Wiring it
 * in naively would have broken existing deployments — the field used to default to a non-null 30s, so
 * anyone who had raised {@code batchTimeout} to, say, 120s would silently have been cut back to 30s.
 * Hence the null default plus the fallback.
 *
 * <p>Lives in {@code com.onec.log.exporter.auth} so it can call the protected resolution method
 * directly. Re-implementing the rule in the test would pass even if the production method were
 * deleted.
 */
class EffectiveRequestTimeoutTest {

    private static final Duration BATCH_TIMEOUT = Duration.ofSeconds(120);

    @TempDir
    Path tempDir;

    /**
     * Builds a real storage and hands it back as {@link AbstractHttpStorage}. The resolution method is
     * protected and declared in this package, so the test calls the production implementation directly
     * instead of re-stating the rule.
     */
    private AbstractHttpStorage<?, ?> storageWithBatchTimeout(Duration batchTimeout, String cursorName) {
        AlloyStorageSettings settings = new AlloyStorageSettings();
        settings.setBatchTimeout(batchTimeout);
        settings.setNodes(List.of(
                new AlloyNode("http://localhost:4318", AuthenticationType.NONE, null, null, null)));
        return new AlloyStorage(settings, tempDir.resolve(cursorName));
    }

    @Test
    void nodesDefaultToNullSoTheFallbackIsDistinguishable() {
        // The whole upgrade-safety argument rests on this: a non-null default would make "left alone"
        // indistinguishable from "explicitly 30s".
        assertNull(new LokiNode().getResponseTimeout());
        assertNull(new AlloyNode("http://localhost:4318", AuthenticationType.NONE, null, null, null)
                .getResponseTimeout());
        assertNull(new VictoriaLogsNode("http://localhost:9428", AuthenticationType.NONE,
                null, null, null, null, null).getResponseTimeout());
    }

    @Test
    void batchTimeoutAppliesWhenResponseTimeoutIsNotConfigured() throws Exception {
        try (var storage = storageWithBatchTimeout(BATCH_TIMEOUT, "cursor-fallback-rule.json")) {
            assertEquals(BATCH_TIMEOUT, storage.effectiveRequestTimeout(null),
                    "a deployment that raised batchTimeout must keep it");
        }
    }

    @Test
    void configuredResponseTimeoutWins() throws Exception {
        Duration configured = Duration.ofSeconds(5);
        try (var storage = storageWithBatchTimeout(BATCH_TIMEOUT, "cursor-configured-rule.json")) {
            assertEquals(configured, storage.effectiveRequestTimeout(configured));
        }
    }

    @Test
    void lokiNodeBuilderPropagatesTheConfiguredValue() {
        LokiNode node = LokiNode.builder()
                .host("http://localhost:3100")
                .responseTimeout(Duration.ofSeconds(7))
                .build();

        assertEquals(Duration.ofSeconds(7), node.getResponseTimeout());
    }

    @Test
    void lokiNodeBuilderLeavesItUnsetWhenNotConfigured() {
        LokiNode node = LokiNode.builder().host("http://localhost:3100").build();

        assertNull(node.getResponseTimeout(), "unset must stay unset, so batchTimeout keeps applying");
    }

    @Test
    void nonPositiveResponseTimeoutIsRejectedAtConstruction() {
        // HttpRequest.Builder#timeout throws on a non-positive duration, and it does so inside the send
        // path — so "0s" (a plausible attempt to disable the timeout) would fail every batch: retry,
        // circuit breaker, spill, repeat. Catch it once instead.
        AlloyStorageSettings settings = new AlloyStorageSettings();
        AlloyNode node = new AlloyNode("http://localhost:4318", AuthenticationType.NONE, null, null, null);
        node.setResponseTimeout(Duration.ZERO);
        settings.setNodes(List.of(node));

        var ex = assertThrows(IllegalArgumentException.class,
                () -> new AlloyStorage(settings, tempDir.resolve("cursor-bad.json")));

        assertTrue(ex.getMessage().contains("responseTimeout"), ex.getMessage());
    }

}
