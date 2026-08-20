package com.onec.log.exporter.spill;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("CloseBudget")
class CloseBudgetTest {

    @Test
    @DisplayName("rejects negative values on both components")
    void rejectsNegativeValues() {
        assertThrows(IllegalArgumentException.class, () -> new CloseBudget(-1L, 1_000L));
        assertThrows(IllegalArgumentException.class, () -> new CloseBudget(1_000L, -1L));
    }

    @Test
    @DisplayName("zero is a valid drain timeout — it disables the drain")
    void zeroDrainIsAllowed() {
        assertEquals(0L, new CloseBudget(0L, 1_000L).drainTimeoutMs());
    }

    /**
     * The defaults duplicate {@code onec.log.shutdown.graceful-timeout-sec + force-timeout-sec} from the
     * starter, which this module cannot depend on. Pinning the number here makes a future divergence a
     * test failure rather than a silent behaviour change for directly constructed writers.
     */
    @Test
    @DisplayName("defaults mirror the starter's shutdown budget of 30s + 5s")
    void defaultsMirrorTheStarterShutdownBudget() {
        assertEquals(2_000L, CloseBudget.DEFAULTS.drainTimeoutMs());
        assertEquals(35_000L, CloseBudget.DEFAULTS.budgetMs());
    }
}
