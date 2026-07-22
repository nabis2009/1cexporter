package com.onec.log.cli.commands;

@SuppressWarnings("java:S115") // lowercase enum constants for picocli CLI compatibility
public enum ExportTarget {
    stdout, clickhouse, elasticsearch, opensearch, logstash, loki, alloy, victorialogs
}
