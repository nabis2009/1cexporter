package com.onec.log.exporter.auth;

import com.onec.log.exporter.alloy.AlloyNode;
import com.onec.log.exporter.alloy.AlloyStorage;
import com.onec.log.exporter.alloy.AlloyStorageSettings;
import com.onec.log.exporter.loki.LokiNode;
import com.onec.log.exporter.loki.LokiStorage;
import com.onec.log.exporter.loki.LokiStorageSettings;
import com.onec.log.exporter.loki.LokiAuthUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the start-up rejection of unusable auth configuration on the HTTP storages (issue #32).
 *
 * <p>Loki, Alloy and VictoriaLogs have no API-key scheme. Configuring one used to produce a WARN from
 * {@code AuthHeaderBuilder} on <em>every</em> POST while the request went out unauthenticated and came
 * back 401 — a permanent log flood instead of a signal. The check now lives in
 * {@code AbstractHttpStorage#checkSettings}, which both constructors call, so it covers Spring beans,
 * {@code DynamicStorageFactory}/{@code storages.json} from the UI and tests from one place. The CLI
 * keeps its own, more lenient policy: {@code StorageWriterFactory} downgrades an unsupported scheme to
 * {@code NONE} with a single warning before the node is ever constructed.
 */
class HttpAuthValidationTest {

    @TempDir
    Path tempDir;

    @Test
    void alloyRejectsApiKeyAtConstruction() {
        AlloyStorageSettings settings = new AlloyStorageSettings();
        settings.setNodes(List.of(new AlloyNode(
                "http://localhost:4318", AuthenticationType.API_KEY, null, null, null)));

        var ex = assertThrows(IllegalArgumentException.class,
                () -> new AlloyStorage(settings, tempDir.resolve("cursor.json")));

        assertTrue(ex.getMessage().contains("API_KEY"), ex.getMessage());
        assertTrue(ex.getMessage().contains("NONE, BASIC or BEARER"),
                "the message must say what to use instead: " + ex.getMessage());
    }

    @Test
    void lokiRejectsApiKeyAtConstruction() {
        LokiStorageSettings settings = new LokiStorageSettings();
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        node.setAuthenticationType(AuthenticationType.API_KEY);
        settings.setNodes(List.of(node));

        var ex = assertThrows(IllegalArgumentException.class,
                () -> new LokiStorage(settings, tempDir.resolve("cursor.json")));

        assertTrue(ex.getMessage().contains("API_KEY"), ex.getMessage());
    }

    @Test
    void bearerWithoutTokenIsRejectedAtConstruction() {
        // Same failure mode as API_KEY and the reason the per-request WARN could be dropped: without a
        // token no Authorization header is emitted, the backend answers 401 on every batch, and nothing
        // above debug level says why. Configuring BEARER and leaving the token empty is never intended.
        AlloyStorageSettings settings = new AlloyStorageSettings();
        settings.setNodes(List.of(new AlloyNode(
                "http://localhost:4318", AuthenticationType.BEARER, null, null, null)));

        var ex = assertThrows(IllegalArgumentException.class,
                () -> new AlloyStorage(settings, tempDir.resolve("cursor-bearer.json")));

        assertTrue(ex.getMessage().contains("bearerToken"), ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\t"})
    void bearerWithUnusableTokenIsRejectedToo(String token) {
        // Whitespace matters: isEmpty() would let "   " through, and the request would go out as
        // "Authorization: Bearer   " — 401 on every batch with no signal, since the per-request WARN
        // was downgraded to debug on the promise that construction catches this.
        LokiStorageSettings settings = new LokiStorageSettings();
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        node.setAuthenticationType(AuthenticationType.BEARER);
        node.setBearerToken(token);
        settings.setNodes(List.of(node));

        assertThrows(IllegalArgumentException.class,
                () -> new LokiStorage(settings, tempDir.resolve("cursor-bearer-blank.json")));
    }

    @Test
    void whitespaceTokenDoesNotInferBearerAuth() {
        // The inference path has the same trap: a whitespace-only token used to select BEARER, which
        // then produced a node the storage now refuses. Treat it as "no token".
        LokiNode node = LokiAuthUtils.createNodeFromLegacyConfig(
                "http://localhost:3100", null, null, "   ", null);

        assertEquals(AuthenticationType.NONE, node.getAuthenticationType());
    }

    @Test
    void supportedSchemesStillConstruct() {
        // The guard must not widen into "reject anything unusual".
        AlloyStorageSettings settings = new AlloyStorageSettings();
        settings.setNodes(List.of(new AlloyNode(
                "http://localhost:4318", AuthenticationType.BEARER, "token", null, null)));

        assertDoesNotThrow(() -> {
            try (AlloyStorage storage = new AlloyStorage(settings, tempDir.resolve("cursor-ok.json"))) {
                assertNotNull(storage);
            }
        });
    }
}
