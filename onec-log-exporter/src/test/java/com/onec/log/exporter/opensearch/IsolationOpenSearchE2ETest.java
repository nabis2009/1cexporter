package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.AbstractOpenSearchE2ETest;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Isolation of two exporters that share one OpenSearch backend with the same {@code databaseName}
 * (and thus the same index) but different {@code storageQualifier} — the foundation feature of release
 * 2.5 (commit 60557d62). Verifies:
 * <ul>
 *   <li>I1 — cursors are isolated: each storage reads back <b>its own</b> position. The two cursor
 *       documents share one cursor index but differ by id ({@code index + "__" + qualifier}).</li>
 *   <li>I2 — data is isolated: with {@code deterministicIds=true}, the per-event {@code _id} is prefixed
 *       with the qualifier, so two exporters writing events with <b>identical</b> {@code (fileName,
 *       endPosition)} coordinates do not overwrite each other — both documents coexist.</li>
 * </ul>
 */
class IsolationOpenSearchE2ETest extends AbstractOpenSearchE2ETest {

    private static final int TIMEOUT_SECONDS = 30;
    private static final Pattern COUNT = Pattern.compile("\"count\"\\s*:\\s*(\\d+)");

    private String index;
    private String cursorIndex;
    private OpenSearchStorage storageA;
    private OpenSearchStorage storageB;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        index = "iso-items-" + suffix;
        cursorIndex = "iso-cursor-" + suffix;
        storageA = new OpenSearchStorage(settings("qualifier-a"), NOPLogger.NOP_LOGGER);
        storageB = new OpenSearchStorage(settings("qualifier-b"), NOPLogger.NOP_LOGGER);
    }

    @AfterEach
    void tearDown() {
        if (storageA != null) {
            storageA.close();
        }
        if (storageB != null) {
            storageB.close();
        }
    }

    @Test
    void twoExportersSameIndexDifferentQualifierAreIsolated() throws Exception {
        // Identical event coordinates from both exporters — only the qualifier differs.
        List<EventLogItem> batch = identicalCoordinateBatch();
        storageA.writeEventLogDataAsync(batch).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        storageB.writeEventLogDataAsync(batch).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        refresh(index + "*");

        // I2 — qualifier-prefixed _id keeps both copies; without it they would collide to 5.
        assertEquals(batch.size() * 2, countDocs(index + "*"),
                "qualifier must isolate per-event _id so identical-coordinate events do not overwrite");

        // I1 — each storage persists and reads back its own cursor (same cursor index, distinct id).
        storageA.saveEventLogPositionAsync(new EventLogPosition("fileA.lgp", 50, 50, 5))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        storageB.saveEventLogPositionAsync(new EventLogPosition("fileB.lgp", 80, 80, 8))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        EventLogPosition posA = storageA.readEventLogPositionAsync().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        EventLogPosition posB = storageB.readEventLogPositionAsync().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertNotNull(posA);
        assertNotNull(posB);
        assertEquals(5, posA.getId());
        assertEquals("fileA.lgp", posA.getFileName());
        assertEquals(8, posB.getId());
        assertEquals("fileB.lgp", posB.getFileName());
    }

    // --- helpers -----------------------------------------------------------------------------------

    private OpenSearchStorageSettings settings(String qualifier) {
        OpenSearchNode node = new OpenSearchNode(getOpenSearchUrl(), AuthenticationType.NONE,
                null, null, null, null);
        OpenSearchStorageSettings s = new OpenSearchStorageSettings();
        s.getNodes().add(node);
        s.setIndex(index);
        s.setCursorIndex(cursorIndex);
        s.setSeparation("M");
        s.setMaximumRetries(2);
        s.setMaxRetryTimeout(Duration.ofSeconds(10));
        s.setDeterministicIds(true);
        s.setStorageQualifier(qualifier);
        return s;
    }

    private static List<EventLogItem> identicalCoordinateBatch() {
        LocalDateTime base = LocalDateTime.of(2024, 6, 15, 10, 0);
        List<EventLogItem> items = new ArrayList<>(5);
        for (int i = 1; i <= 5; i++) {
            items.add(TestDataGenerator.builder()
                    .id(i)
                    .fileName("shared.lgp")
                    .endPosition(i)
                    .lgfEndPosition(i)
                    .dateTime(base.plusMinutes(i))
                    .event("Event_" + i)
                    .build());
        }
        return items;
    }

    private void refresh(String indexPattern) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder()
                    .uri(URI.create(getOpenSearchUrl() + "/" + indexPattern + "/_refresh"))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            client.send(request, HttpResponse.BodyHandlers.discarding());
        }
    }

    private long countDocs(String indexPattern) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder()
                    .uri(URI.create(getOpenSearchUrl() + "/" + indexPattern + "/_count"))
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            Matcher m = COUNT.matcher(response.body());
            assertEquals(true, m.find(), "count missing in _count response: " + response.body());
            return Long.parseLong(m.group(1));
        }
    }
}
