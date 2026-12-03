package com.onec.log.exporter.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.VersionType;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import com.onec.log.exporter.auth.AbstractBulkStorage;
import com.onec.log.exporter.auth.AbstractStorageSettings;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.util.IndexGroupingUtils.IndexBatch;
import com.onec.log.exporter.util.StorageUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

public class ElasticSearchStorage
        extends AbstractBulkStorage<ElasticSearchNode, ElasticSearchClientFactory.ConnectedClient> {

    private static final String INDEX_TEMPLATE_RESOURCE = "elasticsearch/index-template.json";
    private static volatile String indexTemplateJson;

    private final String refreshInterval;

    public ElasticSearchStorage(ElasticSearchStorageSettings settings, Logger logger) {
        this(settings, logger, null, null);
    }

    public ElasticSearchStorage(ElasticSearchStorageSettings settings, Logger logger, ExportMetrics metrics) {
        this(settings, logger, metrics, null);
    }

    /**
     * Internal constructor for testing purposes.
     */
    protected ElasticSearchStorage(ElasticSearchStorageSettings settings,
                                   Logger logger,
                                   ExportMetrics metrics,
                                   ElasticsearchAsyncClient client,
                                   RestClient lowLevelClient) {
        this(settings, logger, metrics,
                client != null ? new ElasticSearchClientFactory.ConnectedClient(client, lowLevelClient) : null);
    }

    private ElasticSearchStorage(ElasticSearchStorageSettings settings,
                                  Logger logger,
                                  ExportMetrics metrics,
                                  ElasticSearchClientFactory.ConnectedClient preConnectedClient) {
        super(settings, settings.getNodes(), ElasticSearchStorage.class, logger, metrics, preConnectedClient);
        this.refreshInterval = settings.getRefreshInterval();
    }

    // === AbstractBulkStorage template methods ===

    @Override
    protected String getStorageType() {
        return "elasticsearch";
    }

    @Override
    protected String getStorageDisplayName() {
        return "ElasticSearch";
    }

    @Override
    protected RuntimeException createStorageException(String message) {
        return new ElasticSearchStorageException(message);
    }

    @Override
    protected RuntimeException createStorageException(String message, Throwable cause) {
        return new ElasticSearchStorageException(message, cause);
    }

    @Override
    protected ElasticSearchClientFactory.ConnectedClient connectToNodes(List<ElasticSearchNode> nodes,
                                                                        Duration maxRetryTimeout,
                                                                        AtomicInteger nodeIndex,
                                                                        String indexName) {
        return ElasticSearchClientFactory.connect(nodes, maxRetryTimeout, nodeIndex, indexName);
    }

    @Override
    protected void closeConnectedClient(ElasticSearchClientFactory.ConnectedClient cc) {
        try {
            cc.close();
        } catch (IOException e) {
            logger.warn("Error closing RestClient", e);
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
    protected CompletableFuture<BulkResult> executeBulk(ElasticSearchClientFactory.ConnectedClient connected,
                                                         IndexBatch batch) {
        ElasticsearchAsyncClient currentClient = connected.asyncClient();
        String indexName = batch.indexName();
        List<EventLogItem> entities = batch.entities();

        List<BulkOperation> operations = new ArrayList<>(entities.size());
        for (EventLogItem entity : entities) {
            String documentId = maybeDocumentId(entity);
            operations.add(BulkOperation.of(b -> b.index(i -> {
                i.index(indexName).document(entity);
                if (documentId != null) {
                    i.id(documentId);
                }
                return i;
            })));
        }

        // No .orTimeout() needed: the ES Java client applies requestTimeout internally
        // via RestClientBuilder, so the returned future already respects the configured timeout.
        return currentClient.bulk(b -> b.index(indexName).operations(operations))
                .thenApply(this::toBulkResult);
    }

    @Override
    protected CompletableFuture<EventLogPosition> doReadPosition(ElasticSearchClientFactory.ConnectedClient connected,
                                                                  String cursorIdx, String cursorId) {
        ElasticsearchAsyncClient currentClient = connected.asyncClient();
        return completeCursorRead(currentClient.get(g -> g.index(cursorIdx).id(cursorId), CursorDoc.class)
                .thenApply(response -> {
                    if (response.found()) {
                        CursorDoc doc = response.source();
                        if (doc != null) {
                            return new EventLogPosition(doc.fileName(), doc.endPosition(), doc.lgfEndPosition(), doc.id());
                        }
                    }
                    return null;
                }));
    }

    /**
     * Saves the cursor as an index-by-fixed-id conditioned on the position id as the external document
     * version, so Elasticsearch itself refuses a write that would move the cursor backwards — see the
     * contract on {@code AbstractBulkStorage#doSavePosition} and {@code externalCursorVersion} for why
     * the condition has to be applied by the cluster and not by a local guard (GitLab #50).
     */
    @Override
    protected CompletableFuture<Void> doSavePosition(ElasticSearchClientFactory.ConnectedClient connected,
                                                      String cursorIdx, String cursorId, CursorDoc doc) {
        ElasticsearchAsyncClient currentClient = connected.asyncClient();
        Long version = externalCursorVersion(doc);
        return completeCursorSave(currentClient.index(i -> {
            i.index(cursorIdx).id(cursorId).document(doc);
            if (version != null) {
                i.versionType(VersionType.External).version(version);
            }
            return i;
        }), doc);
    }

    /**
     * The status is read from both shapes the client produces, because they are not
     * interchangeable and each covers one of the two cursor operations.
     *
     * <p>A cursor read that the cluster answers with an error comes back decoded, as an
     * {@link ElasticsearchException}. A cursor <em>write</em> refused by the monotonic guard does not:
     * the 409 arrives undecoded, as the low-level client's {@link ResponseException}, whose status
     * lives on the raw response. Reading only the first shape left every refused write classified as
     * an unknown failure — harmless while {@code completeCursorSave} reported both outcomes as
     * success, and a spurious cursor failure the moment it stopped (GitLab #75).
     */
    @Override
    protected int httpStatusOf(Throwable cause) {
        if (cause instanceof ElasticsearchException ese) {
            return ese.status();
        }
        if (cause instanceof ResponseException re) {
            return re.getResponse().getStatusLine().getStatusCode();
        }
        return NO_HTTP_STATUS;
    }

    @Override
    protected String errorTypeOf(Throwable cause) {
        if (cause instanceof ElasticsearchException ese && ese.error() != null) {
            return ese.error().type();
        }
        return null;
    }

    @Override
    protected String fixIndexName(String name) {
        return ElasticSearchClientFactory.fixIndexName(name);
    }

    @Override
    protected String getSettingsIndex(AbstractStorageSettings settings) {
        return ((ElasticSearchStorageSettings) settings).getIndex();
    }

    @Override
    protected String getSettingsCursorIndex(AbstractStorageSettings settings) {
        return ((ElasticSearchStorageSettings) settings).getCursorIndex();
    }

    @Override
    protected String getSettingsSeparation(AbstractStorageSettings settings) {
        return ((ElasticSearchStorageSettings) settings).getSeparation();
    }

    @Override
    protected boolean getSettingsDeterministicIds(AbstractStorageSettings settings) {
        return ((ElasticSearchStorageSettings) settings).isDeterministicIds();
    }

    // === Private helpers ===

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
        String indexTemplateName = "oneslogs_" + eventLogItemsIndex;
        Request checkRequest = new Request("HEAD", "_index_template/" + indexTemplateName);

        var connected = connectionManager.getClient();
        if (connected == null) {
            throw new IOException("Client is not connected");
        }

        try {
            RestClient currentLowLevelClient = connected.restClient();
            if (currentLowLevelClient == null) throw new IOException("Low level client is not initialized");
            Response response = currentLowLevelClient.performRequest(checkRequest);
            if (response.getStatusLine().getStatusCode() == 200) return;
        } catch (ResponseException e) {
            if (e.getResponse().getStatusLine().getStatusCode() != 404) {
                throw new IOException("Error checking template existence", e);
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Error checking template existence", e);
        }

        String json = loadIndexTemplate().formatted(eventLogItemsIndex, refreshInterval);

        Request putRequest = new Request("PUT", "_index_template/" + indexTemplateName);
        putRequest.setJsonEntity(json);

        var refreshed = connectionManager.getClient();
        if (refreshed == null) throw new IOException("Client is not connected");
        RestClient currentLowLevelClient = refreshed.restClient();
        if (currentLowLevelClient == null) throw new IOException("Low level client is not initialized");
        Response putResponse = currentLowLevelClient.performRequest(putRequest);
        if (putResponse.getStatusLine().getStatusCode() >= 400) {
            throw new IOException("Failed to create template: " + putResponse.getStatusLine().getReasonPhrase());
        }
    }

    private static String loadIndexTemplate() throws IOException {
        String cached = indexTemplateJson;
        if (cached != null) {
            return cached;
        }
        try (InputStream is = ElasticSearchStorage.class.getClassLoader()
                .getResourceAsStream(INDEX_TEMPLATE_RESOURCE)) {
            if (is == null) {
                throw new IOException("Resource not found: " + INDEX_TEMPLATE_RESOURCE);
            }
            cached = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            indexTemplateJson = cached;
            return cached;
        }
    }
}
