package com.onec.log.exporter.elasticsearch;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.AbstractElasticsearchE2ETest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 2.4→2.5 upgrade (U1, Elasticsearch mirror of {@code LegacyCursorMigrationOpenSearchE2ETest}): an
 * exporter upgraded to use a {@code storageQualifier} must continue from the legacy
 * {@code _id="current_position"} cursor written by 2.4 instead of re-reading the whole log.
 *
 * <p>The fallback lives in {@code AbstractBulkStorage.readEventLogPositionAsync} (shared with OpenSearch);
 * this test exercises it through the Elasticsearch-specific {@code doReadPosition} against a real backend.
 */
class LegacyCursorMigrationElasticsearchE2ETest extends AbstractElasticsearchE2ETest {

    private static final int TIMEOUT_SECONDS = 30;

    private String index;
    private String cursorIndex;
    private ElasticSearchStorage legacyStorage;   // no qualifier → writes _id=current_position (2.4 behaviour)
    private ElasticSearchStorage upgradedStorage; // with qualifier → must fall back to the legacy cursor

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        index = "mig-items-" + suffix;
        cursorIndex = "mig-cursor-" + suffix;
        legacyStorage = new ElasticSearchStorage(settings(null), NOPLogger.NOP_LOGGER);
        upgradedStorage = new ElasticSearchStorage(settings("qualifier-2-5"), NOPLogger.NOP_LOGGER);
    }

    @AfterEach
    void tearDown() {
        if (legacyStorage != null) {
            legacyStorage.close();
        }
        if (upgradedStorage != null) {
            upgradedStorage.close();
        }
    }

    @Test
    void upgradedExporterResumesFromLegacyCurrentPositionCursor() throws Exception {
        // 2.4: a cursor was persisted under the legacy fixed id "current_position".
        EventLogPosition legacyPosition = new EventLogPosition("00000007.lgp", 1234, 1234, 77);
        legacyStorage.saveEventLogPositionAsync(legacyPosition).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        // 2.5: the upgraded exporter (now qualifier-scoped) has no cursor under its new id and must
        // fall back to the legacy one — so it continues from id 77, not from scratch (null).
        EventLogPosition resumed = upgradedStorage.readEventLogPositionAsync()
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertNotNull(resumed, "upgrade must read the legacy cursor, not start from scratch");
        assertEquals(77, resumed.getId());
        assertEquals("00000007.lgp", resumed.getFileName());
        assertEquals(1234, resumed.getEndPosition());

        // After the upgraded exporter persists its own position, it owns a qualifier-scoped cursor and
        // keeps advancing from there (migration complete).
        upgradedStorage.saveEventLogPositionAsync(new EventLogPosition("00000008.lgp", 5000, 5000, 120))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        EventLogPosition afterOwnSave = upgradedStorage.readEventLogPositionAsync()
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertEquals(120, afterOwnSave.getId());
        assertEquals("00000008.lgp", afterOwnSave.getFileName());
    }

    private ElasticSearchStorageSettings settings(String qualifier) {
        ElasticSearchStorageSettings s = new ElasticSearchStorageSettings();
        s.getNodes().add(new ElasticSearchNode(
                getElasticsearchUrl(),
                AuthenticationType.BASIC,
                null, null,
                ELASTICSEARCH_TEST_USERNAME,
                ELASTICSEARCH_TEST_PASSWORD,
                false));
        s.setIndex(index);
        s.setCursorIndex(cursorIndex);
        s.setSeparation("M");
        s.setMaximumRetries(2);
        s.setMaxRetryTimeout(Duration.ofSeconds(10));
        if (qualifier != null) {
            s.setStorageQualifier(qualifier);
        }
        return s;
    }
}
