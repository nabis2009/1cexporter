package com.onec.log.manager;

import com.onec.log.exporter.clickhouse.ClickHouseClient;

public final class ConnectionStringBuilder {

    private ConnectionStringBuilder() {
    }

    public static String buildClickHouseConnectionString(String baseUrl, String dataBaseName) {
        ClickHouseClient.validateDatabaseName(dataBaseName);

        if (baseUrl == null) {
            baseUrl = "";
        }
        baseUrl = baseUrl.trim();
        StringBuilder sb = new StringBuilder(baseUrl);

        if (!baseUrl.isEmpty()) {
            char lastChar = baseUrl.charAt(baseUrl.length() - 1);
            if (lastChar != ';' && lastChar != '?' && lastChar != '&') {
                if (baseUrl.contains("?")) {
                    sb.append("&");
                } else if (baseUrl.contains(";")) {
                    sb.append(";");
                } else {
                    sb.append("?");
                }
            }
        }

        sb.append("Database=").append(dataBaseName);
        return sb.toString();
    }
}
