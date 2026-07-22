package com.onec.log.exporter.auth;

/**
 * Authentication types supported by storage backends.
 *
 * <p>Not all backends support all types:
 * <ul>
 *   <li>Elasticsearch, OpenSearch, Logstash: NONE, BASIC, API_KEY</li>
 *   <li>Loki, Alloy: NONE, BASIC, BEARER</li>
 * </ul>
 */
public enum AuthenticationType {
    NONE(0),
    BASIC(1),
    API_KEY(2),
    BEARER(3);

    private final int value;

    AuthenticationType(int value) {
        this.value = value;
    }

    public int getValue() {
        return value;
    }

    public static AuthenticationType fromInt(int i) {
        for (AuthenticationType type : AuthenticationType.values()) {
            if (type.getValue() == i) {
                return type;
            }
        }
        throw new IllegalArgumentException("Unknown AuthenticationType: " + i);
    }
}
