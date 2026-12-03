package com.onec.log.exporter.auth;

import com.onec.log.model.EventLogPosition;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * How {@link AbstractBulkStorage#completeCursorRead} tells "there is no cursor yet" from
 * "the cursor could not be read" (GitLab #74, narrowed in #76).
 *
 * <p>The distinction decides whether {@code EventLogExporter} starts from the beginning of the
 * journal, so a 404 that did not come from the cluster must not be read as an empty cursor. The
 * error types below are the ones both clients were observed to produce — see the table on
 * {@code completeCursorRead}.
 */
class AbstractBulkStorageCursorReadTest {

    @Test
    void aMissingCursorIndexReadsAsNoCursor() throws Exception {
        try (FakeBulkStorage storage = new FakeBulkStorage(NOPLogger.NOP_LOGGER)) {
            storage.failReadsWith(AbstractBulkStorage.HTTP_NOT_FOUND,
                    AbstractBulkStorage.INDEX_NOT_FOUND_ERROR_TYPE);

            EventLogPosition position = storage.readEventLogPositionAsync().get(5, TimeUnit.SECONDS);

            assertNull(position, "A cursor index that does not exist yet means 'first run'");
        }
    }

    /**
     * GitLab #76: the shape the Elasticsearch client synthesizes for a 404 whose JSON body is not a
     * cluster error — a reverse proxy or gateway answering instead of the cluster.
     */
    @Test
    void aProxy404FromTheElasticsearchClientFailsTheRead() throws Exception {
        try (FakeBulkStorage storage = new FakeBulkStorage(NOPLogger.NOP_LOGGER)) {
            storage.failReadsWith(AbstractBulkStorage.HTTP_NOT_FOUND, "http_status_404");

            assertThrows(ExecutionException.class,
                    () -> storage.readEventLogPositionAsync().get(5, TimeUnit.SECONDS));
        }
    }

    /** The same 404, as the OpenSearch client renders it. */
    @Test
    void aProxy404FromTheOpenSearchClientFailsTheRead() throws Exception {
        try (FakeBulkStorage storage = new FakeBulkStorage(NOPLogger.NOP_LOGGER)) {
            storage.failReadsWith(AbstractBulkStorage.HTTP_NOT_FOUND, "string_error");

            assertThrows(ExecutionException.class,
                    () -> storage.readEventLogPositionAsync().get(5, TimeUnit.SECONDS));
        }
    }

    /** A 404 the backend did not classify at all is not the cluster's "no such index" either. */
    @Test
    void anUntypedNotFoundFailsTheRead() throws Exception {
        try (FakeBulkStorage storage = new FakeBulkStorage(NOPLogger.NOP_LOGGER)) {
            storage.failReadsWith(AbstractBulkStorage.HTTP_NOT_FOUND, null);

            assertThrows(ExecutionException.class,
                    () -> storage.readEventLogPositionAsync().get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void anUnreachableBackendStillFailsTheRead() throws Exception {
        try (FakeBulkStorage storage = new FakeBulkStorage(NOPLogger.NOP_LOGGER)) {
            storage.failReadsWith(503, "unavailable_shards_exception");

            assertThrows(ExecutionException.class,
                    () -> storage.readEventLogPositionAsync().get(5, TimeUnit.SECONDS));
        }
    }
}
