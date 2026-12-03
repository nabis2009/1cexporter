package com.onec.log.exporter.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link StorageUtils#isBulkItemFailure(boolean, int)} — the rule the Elasticsearch and OpenSearch
 * mappers share (issue #32).
 *
 * <p>Both mappers used to derive the failure flag from {@code item.error() != null} alone. An item
 * rejected with 429 or 503 can carry a status and no error object, so those rejections were mapped to
 * "succeeded" and the documents were silently dropped with the cursor advancing.
 */
class StorageUtilsBulkItemFailureTest {

    @Test
    void errorObjectAlwaysMeansFailure() {
        assertTrue(StorageUtils.isBulkItemFailure(true, 201));
        assertTrue(StorageUtils.isBulkItemFailure(true, 400));
    }

    @Test
    void successStatusesWithoutErrorObjectAreSuccesses() {
        assertFalse(StorageUtils.isBulkItemFailure(false, 200));
        assertFalse(StorageUtils.isBulkItemFailure(false, 201), "bulk index returns 201 Created");
    }

    @Test
    void rejectionStatusesWithoutErrorObjectAreFailures() {
        // The regression this rule exists for: rejected but no ErrorCause in the response item.
        assertTrue(StorageUtils.isBulkItemFailure(false, 429), "too many requests");
        assertTrue(StorageUtils.isBulkItemFailure(false, 503), "service unavailable");
        assertTrue(StorageUtils.isBulkItemFailure(false, 400), "mapping rejection");
    }

    @Test
    void redirectStatusesAreFailures() {
        // Nothing in a bulk response should be a 3xx; if it is, we did not persist the document.
        assertTrue(StorageUtils.isBulkItemFailure(false, 301));
    }

    @Test
    void unpopulatedStatusIsTreatedAsFailure() {
        // status is a primitive int: 0 means the field was never set (a mock, or a response we failed
        // to map). Reading that as success is exactly the class of bug this rule closes.
        assertTrue(StorageUtils.isBulkItemFailure(false, 0));
    }
}
