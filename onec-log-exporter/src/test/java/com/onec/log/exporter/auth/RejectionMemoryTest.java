package com.onec.log.exporter.auth;

import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RejectionMemoryTest {

    private static EventLogItem event(String fileName, long endPosition) {
        return TestDataGenerator.builder().fileName(fileName).endPosition(endPosition).build();
    }

    @Test
    @DisplayName("Событие, снова не принятое по той же причине, — не новость")
    void sameRejectionIsNewOnlyOnce() {
        RejectionMemory memory = new RejectionMemory(10);

        assertTrue(memory.recordIfNew(event("a.lgp", 100), "id-1", "mapper_parsing_exception"));
        assertFalse(memory.recordIfNew(event("a.lgp", 100), "id-1", "mapper_parsing_exception"));
    }

    @Test
    @DisplayName("Другая причина или другое событие — новость")
    void otherReasonOrOtherEventIsNew() {
        RejectionMemory memory = new RejectionMemory(10);
        memory.recordIfNew(event("a.lgp", 100), "id-1", "mapper_parsing_exception");

        assertTrue(memory.recordIfNew(event("a.lgp", 100), "id-1", "index_closed_exception"));
        assertTrue(memory.recordIfNew(event("a.lgp", 200), "id-2", "mapper_parsing_exception"));
        assertTrue(memory.recordIfNew(event("b.lgp", 100), "id-3", "mapper_parsing_exception"));
    }

    /**
     * With {@code deterministic-ids} off — the default — the backend assigns a new {@code _id} to every
     * request and quotes it in parse errors. Keyed by that id, a replayed batch would be news every time.
     */
    @Test
    @DisplayName("Новый _id от бэкенда при повторе не делает непринятое событие новостью")
    void regeneratedDocumentIdIsNotNews() {
        RejectionMemory memory = new RejectionMemory(10);
        memory.recordIfNew(event("a.lgp", 100), "Xk1", "failed to parse field [f] in document with id 'Xk1'");

        assertFalse(memory.recordIfNew(event("a.lgp", 100), "Qz9",
                "failed to parse field [f] in document with id 'Qz9'"));
    }

    @Test
    @DisplayName("Сверх ёмкости забывается событие, дольше всех не встречавшееся непринятым")
    void forgetsLeastRecentlySeenBeyondCapacity() {
        RejectionMemory memory = new RejectionMemory(2);
        memory.recordIfNew(event("a.lgp", 1), null, "r");
        memory.recordIfNew(event("a.lgp", 2), null, "r");
        memory.recordIfNew(event("a.lgp", 1), null, "r"); // seen again: now the most recent
        memory.recordIfNew(event("a.lgp", 3), null, "r"); // evicts position 2

        assertFalse(memory.recordIfNew(event("a.lgp", 1), null, "r"));
        assertTrue(memory.recordIfNew(event("a.lgp", 2), null, "r"));
    }

    /** The limit the class documents: the reason is kept as its hash, and these two share one. */
    @Test
    @DisplayName("Две причины одного события с одним хешем читаются как одна")
    void reasonsWithCollidingHashesReadAsOne() {
        RejectionMemory memory = new RejectionMemory(10);
        memory.recordIfNew(event("a.lgp", 100), null, "Aa");

        assertFalse(memory.recordIfNew(event("a.lgp", 100), null, "BB"));
    }

    @Test
    void rejectsNonPositiveCapacity() {
        assertThrows(IllegalArgumentException.class, () -> new RejectionMemory(0));
    }
}
