package com.onec.log.server.health;

import com.onec.log.core.util.CredentialMasker;
import com.onec.log.exporter.clickhouse.ClickHouseClient;
import com.onec.log.starter.OnecLogProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.Statement;

@Component
@ConditionalOnProperty(prefix = "onec.log.clickhouse", name = "enabled", havingValue = "true")
public class ClickHouseHealthIndicator extends AbstractClientHealthIndicator<ClickHouseClient> {

    private final OnecLogProperties properties;

    public ClickHouseHealthIndicator(OnecLogProperties properties) {
        this.properties = properties;
        initializeClient();
    }

    @Override
    protected ClickHouseClient createClient() throws Exception {
        if (properties.getClickhouse() == null ||
            properties.getClickhouse().getUrl() == null ||
            properties.getClickhouse().getUrl().trim().isEmpty()) {
            return null;
        }

        String connString = buildConnectionString();
        ClickHouseClient client = new ClickHouseClient(connString);
        log.info("ClickHouse health indicator initialized with database: {}", client.getDatabaseName());
        return client;
    }

    @Override
    protected Health doHealthCheck(ClickHouseClient client) throws Exception {
        try (Connection connection = client.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1");
            return Health.up().withDetail("database", client.getDatabaseName()).build();
        }
    }

    @Override
    protected void closeClient(ClickHouseClient client) {
        client.close();
    }

    @Override
    protected String storageName() {
        return "ClickHouse";
    }

    @Override
    protected String sanitizeMessage(String message) {
        if (message == null) {
            return "Unknown error";
        }
        return CredentialMasker.mask(message);
    }

    private String buildConnectionString() {
        String connString = properties.getClickhouse().getUrl();
        if (connString == null) connString = "";
        if (!connString.endsWith(";") && !connString.isEmpty()) connString += ";";

        if (properties.getClickhouse().getUsername() != null && !properties.getClickhouse().getUsername().isEmpty())
            connString += "User=" + properties.getClickhouse().getUsername() + ";";
        if (properties.getClickhouse().getPassword() != null && !properties.getClickhouse().getPassword().isEmpty())
            connString += "Password=" + properties.getClickhouse().getPassword() + ";";

        if (ClickHouseClient.extractDatabaseName(connString) == null) {
            connString += "Database=system;";
        }

        return connString;
    }
}
