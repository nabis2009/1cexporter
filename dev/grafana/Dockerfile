FROM grafana/grafana:12.1.0

RUN grafana cli plugins install grafana-clickhouse-datasource && \
    grafana cli plugins install victoriametrics-logs-datasource && \
    grafana cli plugins install grafana-opensearch-datasource
