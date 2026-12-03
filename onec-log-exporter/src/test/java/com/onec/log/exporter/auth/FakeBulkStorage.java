package com.onec.log.exporter.auth;

import com.onec.log.exporter.opensearch.OpenSearchNode;
import com.onec.log.exporter.util.IndexGroupingUtils.IndexBatch;
import com.onec.log.model.EventLogPosition;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Backend stand-in for the parts of {@link AbstractBulkStorage} that classify cursor I/O:
 * {@link AbstractBulkStorage#completeCursorSave} and {@link AbstractBulkStorage#completeCursorRead}.
 *
 * <p>Both are driven by {@link StatusException}, which carries exactly what the real backends'
 * exceptions carry and what the classification consults — an HTTP status and an error type.
 * The observed shapes are documented on {@link AbstractBulkStorage#completeCursorRead}.
 *
 * <p>Its bulk path is inert; a subclass that needs one overrides {@link #executeBulk}.
 */
class FakeBulkStorage extends AbstractBulkStorage<OpenSearchNode, Object> {

    /** Failure carrying the status and error type {@code httpStatusOf}/{@code errorTypeOf} report. */
    static final class StatusException extends RuntimeException {
        private final int status;
        private final String errorType;

        StatusException(int status, String errorType) {
            super("status " + status + (errorType == null ? "" : " [" + errorType + "]"));
            this.status = status;
            this.errorType = errorType;
        }
    }

    private final AtomicInteger saveAttempts = new AtomicInteger();
    private volatile StatusException saveFailure;
    private volatile StatusException readFailure;
    private volatile EventLogPosition storedPosition;

    FakeBulkStorage(Logger logger) {
        this(settings(), logger);
    }

    FakeBulkStorage(AbstractStorageSettings settings, Logger logger) {
        super(settings, List.of(new OpenSearchNode(
                        "http://localhost:9200", AuthenticationType.NONE, null, null, null, null)),
                FakeBulkStorage.class, logger, null, new Object());
    }

    private static AbstractStorageSettings settings() {
        AbstractStorageSettings s = new AbstractStorageSettings() {};
        s.setMaximumRetries(1);
        s.setRetryBaseDelayMs(1);
        s.setMaxRetryTimeout(Duration.ofMillis(10));
        return s;
    }

    // === Test control ===

    /**
     * Makes every subsequent cursor write fail with the given backend status — the only thing
     * {@code completeCursorSave} consults, so no error type is offered here.
     *
     * <p>Deliberately not named {@code refuse…}: in this codebase a <em>refusal</em> is the 409 the
     * monotonic guard produces, which is not a failure, and the two must not blur together.
     */
    FakeBulkStorage failSavesWith(int status) {
        saveFailure = new StatusException(status, null);
        return this;
    }

    /** Makes every subsequent cursor write succeed. */
    FakeBulkStorage acceptSaves() {
        saveFailure = null;
        return this;
    }

    /** Makes every subsequent cursor read fail with the given backend status and error type. */
    FakeBulkStorage failReadsWith(int status, String errorType) {
        readFailure = new StatusException(status, errorType);
        return this;
    }

    int saveAttempts() {
        return saveAttempts.get();
    }

    EventLogPosition storedPosition() {
        return storedPosition;
    }

    // === Cursor I/O under test ===

    @Override
    protected CompletableFuture<Void> doSavePosition(Object connected, String cursorIdx,
                                                      String cursorId, CursorDoc doc) {
        saveAttempts.incrementAndGet();
        StatusException failure = saveFailure;
        CompletableFuture<Void> save;
        if (failure == null) {
            storedPosition = new EventLogPosition(doc.fileName(), doc.endPosition(), doc.lgfEndPosition(), doc.id());
            save = CompletableFuture.completedFuture(null);
        } else {
            save = CompletableFuture.failedFuture(failure);
        }
        return completeCursorSave(save, doc);
    }

    @Override
    protected CompletableFuture<EventLogPosition> doReadPosition(Object connected, String cursorIdx, String cursorId) {
        StatusException failure = readFailure;
        return completeCursorRead(failure == null
                ? CompletableFuture.completedFuture(storedPosition)
                : CompletableFuture.failedFuture(failure));
    }

    @Override
    protected int httpStatusOf(Throwable cause) {
        return cause instanceof StatusException se ? se.status : NO_HTTP_STATUS;
    }

    @Override
    protected String errorTypeOf(Throwable cause) {
        return cause instanceof StatusException se ? se.errorType : null;
    }

    // === Inert remainder ===

    @Override protected CompletableFuture<BulkResult> executeBulk(Object connected, IndexBatch batch) {
        return CompletableFuture.completedFuture(new BulkResult(false, List.of()));
    }
    @Override protected String getStorageType() { return "fake"; }
    @Override protected String getStorageDisplayName() { return "Fake"; }
    @Override protected RuntimeException createStorageException(String message) { return new RuntimeException(message); }
    @Override protected RuntimeException createStorageException(String message, Throwable cause) { return new RuntimeException(message, cause); }
    @Override protected Object connectToNodes(List<OpenSearchNode> nodes, Duration maxRetryTimeout, AtomicInteger nodeIndex, String indexName) { return new Object(); }
    @Override protected void closeConnectedClient(Object client) { /* no-op */ }
    @Override protected void onClientConnected() { /* no-op */ }
    @Override protected String fixIndexName(String name) { return name; }
    @Override protected String getSettingsIndex(AbstractStorageSettings settings) { return "test-index"; }
    @Override protected String getSettingsCursorIndex(AbstractStorageSettings settings) { return null; }
    @Override protected String getSettingsSeparation(AbstractStorageSettings settings) { return ""; }
    @Override protected boolean getSettingsDeterministicIds(AbstractStorageSettings settings) { return false; }
}
