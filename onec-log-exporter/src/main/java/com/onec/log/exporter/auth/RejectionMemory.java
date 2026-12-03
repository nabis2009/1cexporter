package com.onec.log.exporter.auth;

import com.onec.log.model.EventLogItem;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Document rejections a bulk storage has already logged, so that a batch refused again — on the next
 * retry attempt, or on every replay of a hopeless spill batch — does not repeat its per-document WARN
 * each time (issue #112).
 *
 * <p>Keyed by the event (file and end position) and the reason: the same event refused for another
 * reason is news. Not by the document {@code _id} of the response: with {@code deterministic-ids}
 * off — the default — the backend generates it anew for every request. For the same reason the id is
 * cut out of the reason before comparing: Elasticsearch and OpenSearch quote it in parse errors.
 *
 * <p>The reason is kept as its hash, not as text: a parse error quotes a preview of the field's value,
 * and the text would make the memory's size depend on what the documents hold. The price is that two
 * reasons of one event whose hashes collide read as one, and the second goes to DEBUG.
 *
 * <p>Bounded: once full, the least recently seen rejection is forgotten and is logged again the next
 * time — no worse than without this memory. Lives as long as the storage instance, that is one
 * exporter session, like the replay's own memory of failed files.
 */
final class RejectionMemory {

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<Key, Boolean> seen;

    /**
     * @param capacity rejections remembered at most; must be positive
     */
    RejectionMemory(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        this.seen = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Key, Boolean> eldest) {
                return size() > capacity;
            }
        };
    }

    /**
     * Remembers a rejection and tells whether it is the first time.
     *
     * @param entity     the rejected event
     * @param documentId the document {@code _id} the backend reported; may be null
     * @param reason     the backend's reason; may be null
     * @return true when this event has not been seen refused for this reason, or was forgotten since;
     *         a reason whose hash matches one already seen for the event counts as seen
     */
    boolean recordIfNew(EventLogItem entity, @Nullable String documentId, @Nullable String reason) {
        Key key = new Key(entity.getFileName(), entity.getEndPosition(),
                Objects.hashCode(withoutId(reason, documentId)));
        lock.lock();
        try {
            return seen.put(key, Boolean.TRUE) == null;
        } finally {
            lock.unlock();
        }
    }

    @Nullable
    private static String withoutId(@Nullable String reason, @Nullable String documentId) {
        return reason == null || documentId == null || documentId.isEmpty()
                ? reason
                : reason.replace(documentId, "");
    }

    private record Key(String fileName, long endPosition, int reasonHash) {}
}
