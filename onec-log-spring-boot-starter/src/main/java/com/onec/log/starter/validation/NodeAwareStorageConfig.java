package com.onec.log.starter.validation;

import com.onec.log.exporter.auth.AbstractStorageNode;

import java.util.Collection;

/**
 * Extended storage configuration interface for storage types that support
 * a list of nodes as an alternative to a single URL.
 *
 * <p>Implemented by Elasticsearch, OpenSearch, Logstash, Loki, Alloy,
 * and VictoriaLogs configurations.
 *
 * @param <N> the node type
 */
public interface NodeAwareStorageConfig<N extends AbstractStorageNode> extends StorageConfig {

    Collection<N> getNodes();
}
