package com.onec.log.core;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreClassesTest {

    @Test
    void testStorageTypeValues() {
        assertThat(StorageType.values()).hasSize(10);
    }

    @Test
    void testCancellationToken() {
        CancellationToken token = () -> true;
        assertTrue(token.isCancellationRequested());

        CancellationToken falseToken = () -> false;
        assertFalse(falseToken.isCancellationRequested());
    }

    @Test
    void testCancellationTokenNone() {
        assertFalse(CancellationToken.NONE.isCancellationRequested());
    }
}
