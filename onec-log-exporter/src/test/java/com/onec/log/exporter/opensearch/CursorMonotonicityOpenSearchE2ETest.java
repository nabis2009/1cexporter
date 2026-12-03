package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.AbstractOpenSearchE2ETest;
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
 * GitLab #50, OpenSearch mirror of {@code CursorMonotonicityElasticsearchE2ETest}: the cursor must not
 * roll backwards when an older save lands after a newer one.
 *
 * <p>See the Elasticsearch test for why the interleaving happens ({@code CursorWatermarkPersister}
 * abandons a save once {@code saveTimeout} elapses without cancelling the in-flight request) and why
 * issuing the older write last reproduces its observable end state.
 */
class CursorMonotonicityOpenSearchE2ETest extends AbstractOpenSearchE2ETest {

    private static final int TIMEOUT_SECONDS = 30;

    private String index;
    private String cursorIndex;
    private OpenSearchStorage storage;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        index = "cur-items-" + suffix;
        cursorIndex = "cur-cursor-" + suffix;
        storage = new OpenSearchStorage(settings(), NOPLogger.NOP_LOGGER);
    }

    @AfterEach
    void tearDown() {
        if (storage != null) {
            storage.close();
        }
    }

    @Test
    void staleCursorSaveDoesNotRollBackDurablePosition() throws Exception {
        save("00000010.lgp", 4000, 40);

        // The straggler abandoned by saveTimeout finally reaches the cluster.
        save("00000009.lgp", 3000, 30);

        EventLogPosition durable = read();
        assertNotNull(durable, "cursor must exist after the first save");
        assertEquals(40, durable.getId(), "an older watermark must not overwrite a newer one");
        assertEquals("00000010.lgp", durable.getFileName());
        assertEquals(4000, durable.getEndPosition());
    }

    @Test
    void newerCursorSaveStillAdvancesPosition() throws Exception {
        save("00000010.lgp", 4000, 40);
        save("00000011.lgp", 5000, 41);

        EventLogPosition durable = read();
        assertNotNull(durable);
        assertEquals(41, durable.getId(), "the guard must not block a genuinely newer watermark");
        assertEquals("00000011.lgp", durable.getFileName());
        assertEquals(5000, durable.getEndPosition());
    }

    @Test
    void repeatedSaveOfTheSameWatermarkIsNotAFailure() throws Exception {
        save("00000010.lgp", 4000, 40);
        // A retry of the same watermark must complete normally, not fail the persister's future.
        save("00000010.lgp", 4000, 40);

        EventLogPosition durable = read();
        assertNotNull(durable);
        assertEquals(40, durable.getId());
    }

    private void save(String fileName, long endPosition, long id) throws Exception {
        storage.saveEventLogPositionAsync(new EventLogPosition(fileName, endPosition, endPosition, id))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private EventLogPosition read() throws Exception {
        return storage.readEventLogPositionAsync().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private OpenSearchStorageSettings settings() {
        OpenSearchNode node = new OpenSearchNode(getOpenSearchUrl(), AuthenticationType.NONE,
                null, null, null, null);
        OpenSearchStorageSettings s = new OpenSearchStorageSettings();
        s.getNodes().add(node);
        s.setIndex(index);
        s.setCursorIndex(cursorIndex);
        s.setSeparation("M");
        s.setMaximumRetries(2);
        s.setMaxRetryTimeout(Duration.ofSeconds(10));
        s.setStorageQualifier("cursor-monotonicity");
        return s;
    }
}
