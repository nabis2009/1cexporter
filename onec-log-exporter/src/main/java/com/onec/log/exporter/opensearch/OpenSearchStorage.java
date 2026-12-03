package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AbstractBulkStorage;
import com.onec.log.exporter.auth.AbstractStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.util.IndexGroupingUtils.IndexBatch;
import com.onec.log.exporter.util.StorageUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.OpenSearchException;
import org.opensearch.client.opensearch._types.Refresh;
import org.opensearch.client.opensearch._types.VersionType;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.GetRequest;
import org.opensearch.client.opensearch.core.IndexRequest;
import org.opensearch.client.opensearch.core.bulk.BulkOperation;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.opensearch.client.opensearch.indices.ExistsIndexTemplateRequest;
import org.opensearch.client.opensearch.indices.PutIndexTemplateRequest;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ResponseException;
import org.slf4j.Logger;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * OpenSearch storage implementation for event log export.
 *
 * <p>Extends {@link AbstractBulkStorage} with OpenSearch-specific Bulk API,
 * cursor management, and index template creation.
 */
public class OpenSearchStorage
        extends AbstractBulkStorage<OpenSearchNode, OpenSearchClientFactory.ConnectedClient> {

    /** Name of the custom Russian morphological analyzer registered in the index template. */
    private static final String RU_ANALYZER = "ru_msg";

    private final String refreshInterval;

    public OpenSearchStorage(OpenSearchStorageSettings settings, Logger logger) {
        this(settings, logger, null, null);
    }

    public OpenSearchStorage(OpenSearchStorageSettings settings, Logger logger, ExportMetrics metrics) {
        this(settings, logger, metrics, null);
    }

    /**
     * Internal constructor for testing purposes.
     */
    protected OpenSearchStorage(OpenSearchStorageSettings settings,
                                Logger logger,
                                ExportMetrics metrics,
                                OpenSearchAsyncClient asyncClient,
                                OpenSearchClient syncClient,
                                OpenSearchTransport transport) {
        this(settings, logger, metrics,
                asyncClient != null ? new OpenSearchClientFactory.ConnectedClient(asyncClient, syncClient, transport) : null);
    }

    private OpenSearchStorage(OpenSearchStorageSettings settings,
                               Logger logger,
                               ExportMetrics metrics,
                               OpenSearchClientFactory.ConnectedClient preConnectedClient) {
        super(settings, settings.getNodes(), OpenSearchStorage.class, logger, metrics, preConnectedClient);
        this.refreshInterval = settings.getRefreshInterval();
    }

    // === AbstractBulkStorage template methods ===

    @Override
    protected String getStorageType() {
        return "opensearch";
    }

    @Override
    protected String getStorageDisplayName() {
        return "OpenSearch";
    }

    @Override
    protected RuntimeException createStorageException(String message) {
        return new OpenSearchStorageException(message);
    }

    @Override
    protected RuntimeException createStorageException(String message, Throwable cause) {
        return new OpenSearchStorageException(message, cause);
    }

    @Override
    protected OpenSearchClientFactory.ConnectedClient connectToNodes(List<OpenSearchNode> nodes,
                                                                      Duration maxRetryTimeout,
                                                                      AtomicInteger nodeIndex,
                                                                      String indexName) {
        return OpenSearchClientFactory.connect(nodes, nodeIndex, indexName);
    }

    @Override
    protected void closeConnectedClient(OpenSearchClientFactory.ConnectedClient cc) {
        try {
            cc.close();
        } catch (Exception e) {
            logger.warn("Error closing OpenSearch transport", e);
        }
    }

    @Override
    protected void onClientConnected() {
        try {
            createIndexTemplateSync();
        } catch (Exception e) {
            logger.error("Failed to ensure index template: {}", e.getMessage());
        }
    }

    @Override
    protected CompletableFuture<BulkResult> executeBulk(OpenSearchClientFactory.ConnectedClient connected,
                                                         IndexBatch batch) {
        OpenSearchAsyncClient client = connected.asyncClient();

        String indexName = batch.indexName();
        List<EventLogItem> entities = batch.entities();
        List<BulkOperation> operations = new ArrayList<>(entities.size());
        for (EventLogItem entity : entities) {
            String documentId = maybeDocumentId(entity);
            operations.add(BulkOperation.of(b -> b.index(io -> {
                io.index(indexName).document(entity);
                if (documentId != null) {
                    io.id(documentId);
                }
                return io;
            })));
        }

        BulkRequest bulkRequest = new BulkRequest.Builder()
                .index(indexName)
                .operations(operations)
                .build();

        try {
            return client.bulk(bulkRequest)
                    .orTimeout(getMaxRetryTimeoutMs(), TimeUnit.MILLISECONDS)
                    .thenApply(this::toBulkResult);
        } catch (IOException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    @Override
    protected CompletableFuture<EventLogPosition> doReadPosition(OpenSearchClientFactory.ConnectedClient connected,
                                                                  String cursorIdx, String cursorId) {
        OpenSearchAsyncClient client = connected.asyncClient();

        GetRequest request = new GetRequest.Builder()
                .index(cursorIdx)
                .id(cursorId)
                .build();

        CompletableFuture<EventLogPosition> read;
        try {
            read = client.get(request, CursorDoc.class)
                    .thenApply(response -> {
                        if (response.found()) {
                            CursorDoc doc = response.source();
                            if (doc != null) {
                                return new EventLogPosition(doc.fileName(), doc.endPosition(), doc.lgfEndPosition(), doc.id());
                            }
                        }
                        return null;
                    });
        } catch (IOException e) {
            // The request never left this process; classified alongside the async failures so that a
            // transport error is not mistaken for "there is no cursor" (GitLab #74).
            read = CompletableFuture.failedFuture(e);
        }
        return completeCursorRead(read);
    }

    /**
     * Saves the cursor with {@link Refresh#False}. The cursor is read back via GET-by-{@code _id}
     * (see {@link #doReadPosition}), which is realtime in OpenSearch and serves the document directly
     * from the in-memory translog without waiting for a refresh — so a forced refresh on every save
     * is unnecessary and was the dominant cost of cursor persistence (~12.5 ms per save in benchmarks).
     * Durability is preserved by the default {@code index.translog.durability=request}, which fsyncs
     * the translog before the index call returns.
     *
     * <p>The write is conditioned on the position id as the external document version, so OpenSearch
     * itself refuses one that would move the cursor backwards — see the contract on
     * {@code AbstractBulkStorage#doSavePosition} and {@code externalCursorVersion} for why the condition
     * has to be applied by the cluster and not by a local guard (GitLab #50).
     */
    @Override
    protected CompletableFuture<Void> doSavePosition(OpenSearchClientFactory.ConnectedClient connected,
                                                      String cursorIdx, String cursorId, CursorDoc doc) {
        OpenSearchAsyncClient client = connected.asyncClient();

        IndexRequest.Builder<CursorDoc> builder = new IndexRequest.Builder<CursorDoc>()
                .index(cursorIdx)
                .id(cursorId)
                .document(doc)
                .refresh(Refresh.False);
        Long version = externalCursorVersion(doc);
        if (version != null) {
            builder.versionType(VersionType.External).version(version);
        }
        IndexRequest<CursorDoc> request = builder.build();

        CompletableFuture<?> save;
        try {
            save = client.index(request).orTimeout(getMaxRetryTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (IOException e) {
            // The request never left this process; classified alongside the async failures so it is not
            // reported to the persister as a written cursor (GitLab #75), mirroring doReadPosition.
            save = CompletableFuture.failedFuture(e);
        }
        return completeCursorSave(save, doc);
    }

    /**
     * The status is read from both shapes the client produces, because they are not
     * interchangeable and each covers one of the two cursor operations.
     *
     * <p>A cursor read that the cluster answers with an error comes back decoded, as an
     * {@link OpenSearchException}. A cursor <em>write</em> refused by the monotonic guard does not:
     * the 409 arrives undecoded, as the transport's {@link ResponseException}, which carries only the
     * raw status. Reading only the first shape left every refused write classified as an unknown
     * failure — harmless while {@code completeCursorSave} reported both outcomes as success, and a
     * spurious cursor failure the moment it stopped (GitLab #75).
     */
    @Override
    protected int httpStatusOf(Throwable cause) {
        if (cause instanceof OpenSearchException ose) {
            return ose.status();
        }
        if (cause instanceof ResponseException re) {
            return re.status();
        }
        return NO_HTTP_STATUS;
    }

    @Override
    protected String errorTypeOf(Throwable cause) {
        if (cause instanceof OpenSearchException ose && ose.error() != null) {
            return ose.error().type();
        }
        return null;
    }

    @Override
    protected String fixIndexName(String name) {
        return OpenSearchClientFactory.fixIndexName(name);
    }

    @Override
    protected String getSettingsIndex(AbstractStorageSettings settings) {
        return ((OpenSearchStorageSettings) settings).getIndex();
    }

    @Override
    protected String getSettingsCursorIndex(AbstractStorageSettings settings) {
        return ((OpenSearchStorageSettings) settings).getCursorIndex();
    }

    @Override
    protected String getSettingsSeparation(AbstractStorageSettings settings) {
        return ((OpenSearchStorageSettings) settings).getSeparation();
    }

    @Override
    protected boolean getSettingsDeterministicIds(AbstractStorageSettings settings) {
        return ((OpenSearchStorageSettings) settings).isDeterministicIds();
    }

    // === Private helpers ===

    private long getMaxRetryTimeoutMs() {
        return getMaxRetryTimeout().toMillis();
    }

    private BulkResult toBulkResult(BulkResponse response) {
        List<BulkItemResult> items = response.items().stream()
                .map(this::toBulkItemResult)
                .toList();
        return new BulkResult(response.errors(), items);
    }

    private BulkItemResult toBulkItemResult(BulkResponseItem item) {
        var error = item.error();
        // Status is consulted alongside the error object: a 429/503 rejection can arrive without one,
        // and treating that as a success let rejected documents slip past silently. Rule shared with
        // the OpenSearch/Elasticsearch twin via StorageUtils so the two cannot drift.
        int status = item.status();
        return new BulkItemResult(
                item.id(),
                StorageUtils.isBulkItemFailure(error != null, status),
                error != null ? error.reason() : "HTTP " + status
        );
    }

    private void createIndexTemplateSync() throws IOException {
        var connected = connectionManager.getClient();
        if (connected == null) {
            throw new IOException("Client is not connected");
        }
        OpenSearchClient client = connected.syncClient();
        if (client == null) {
            throw new IOException("Sync client is not initialized");
        }

        String indexTemplateName = "oneslogs_" + eventLogItemsIndex;

        try {
            boolean exists = client.indices().existsIndexTemplate(
                    new ExistsIndexTemplateRequest.Builder().name(indexTemplateName).build()
            ).value();
            if (exists) {
                return;
            }
        } catch (Exception e) {
            logger.debug("Template check failed, will try to create: {}", e.getMessage());
        }

        warnOnConflictingTemplates(client, indexTemplateName, eventLogItemsIndex + "-*");

        PutIndexTemplateRequest templateRequest = new PutIndexTemplateRequest.Builder()
                .name(indexTemplateName)
                .indexPatterns(List.of(eventLogItemsIndex + "-*"))
                .template(t -> t
                        .settings(s -> s
                                .codec("best_compression")
                                .refreshInterval(ri -> ri.time(refreshInterval))
                                // ru_msg: Russian morphological analysis for free-text fields (task 5.3).
                                // Applies only to NEW indices created from this template; existing indices
                                // keep their mapping (analyzer cannot be changed in place — reindex required).
                                .analysis(an -> an
                                        .filter("ru_stop", tf -> tf.definition(d -> d.stop(st -> st.stopwords("_russian_"))))
                                        .filter("ru_stemmer", tf -> tf.definition(d -> d.stemmer(stm -> stm.language("russian"))))
                                        .analyzer(RU_ANALYZER, az -> az.custom(c -> c
                                                .tokenizer("standard")
                                                .filter("lowercase", "ru_stop", "ru_stemmer")))))
                        .mappings(m -> m
                                .properties("fileName", p -> p.keyword(k -> k))
                                .properties("endPosition", p -> p.long_(l -> l))
                                .properties("lgfEndPosition", p -> p.long_(l -> l))
                                .properties("id", p -> p.long_(l -> l))
                                .properties("dateTime", p -> p.date(d -> d))
                                .properties("severity", p -> p.keyword(k -> k))
                                .properties("server", p -> p.keyword(k -> k))
                                .properties("metadata", p -> p.keyword(k -> k
                                        .fields("text", f -> f.text(txt -> txt.analyzer(RU_ANALYZER)))))
                                .properties("data", p -> p.text(txt -> txt.analyzer(RU_ANALYZER)))
                                .properties("transactionDateTime", p -> p.date(d -> d))
                                .properties("transactionStatus", p -> p.keyword(k -> k))
                                .properties("session", p -> p.long_(l -> l))
                                .properties("mainPort", p -> p.integer(i -> i))
                                .properties("transactionNumber", p -> p.long_(l -> l))
                                .properties("addPort", p -> p.integer(i -> i))
                                .properties("computer", p -> p.keyword(k -> k))
                                .properties("application", p -> p.keyword(k -> k))
                                .properties("userUuid", p -> p.keyword(k -> k))
                                .properties("comment", p -> p.text(txt -> txt.analyzer(RU_ANALYZER)))
                                .properties("connection", p -> p.long_(l -> l))
                                .properties("event", p -> p.keyword(k -> k))
                                .properties("metadataUuid", p -> p.keyword(k -> k))
                                .properties("dataPresentation", p -> p.text(txt -> txt.analyzer(RU_ANALYZER)))
                                .properties("user", p -> p.keyword(k -> k))
                        )
                )
                .build();

        client.indices().putIndexTemplate(templateRequest);
        logger.info("Created index template: {}", indexTemplateName);
    }

    /**
     * Warns if any <em>other</em> index template has an {@code index_patterns} entry that overlaps the
     * pattern this exporter is about to register ({@code <index>-*}). Such an overlap means an admin
     * template (managed centrally, possibly with different mappings/ILM and a different priority) also
     * matches our indices — a silent priority conflict (ТЗ 6.3). We log it and still create our template;
     * the operator decides whether to disable auto-creation or align the templates.
     */
    private void warnOnConflictingTemplates(OpenSearchClient client, String ownName, String ownPattern) {
        try {
            String sampleIndex = eventLogItemsIndex + "-000000";
            var response = client.indices().getIndexTemplate(g -> g);
            response.indexTemplates().stream()
                    .filter(item -> !item.name().equals(ownName))
                    .forEach(item -> item.indexTemplate().indexPatterns().stream()
                            .filter(pattern -> globMatches(pattern, sampleIndex))
                            .forEach(pattern -> logger.warn(
                                    "Index template '{}' has pattern '{}' overlapping this exporter's '{}' "
                                            + "(matches index '{}'): template priority conflict possible. "
                                            + "Align the templates or manage them centrally and disable auto-creation.",
                                    item.name(), pattern, ownPattern, sampleIndex)));
        } catch (Exception e) {
            logger.debug("Could not enumerate index templates for conflict detection: {}", e.getMessage());
        }
    }

    /** Minimal index-pattern glob match ({@code *} and {@code ?}) against a concrete index name. */
    private static boolean globMatches(String glob, String value) {
        StringBuilder regex = new StringBuilder(glob.length() + 8);
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            switch (c) {
                case '*' -> regex.append(".*");
                case '?' -> regex.append('.');
                default -> regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return value.matches(regex.toString());
    }
}
