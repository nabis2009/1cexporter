package com.onec.log.exporter.loki;

/**
 * Compression algorithm for Loki Push API requests.
 */
public enum CompressionType {
    SNAPPY,
    GZIP,
    NONE
}
