package com.onec.log.server.health;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/**
 * Base class for storage health indicators with lazy client initialization,
 * auto-reconnect on failure, and graceful cleanup.
 *
 * @param <T> the type of storage client
 */
abstract class AbstractClientHealthIndicator<T> implements HealthIndicator {

    protected final Logger log = LoggerFactory.getLogger(getClass());

    private T client;

    protected AbstractClientHealthIndicator() {
        // Subclass fields are not yet initialized when super() runs,
        // so defer client creation to the first health() call.
    }

    protected void initializeClient() {
        try {
            this.client = createClient();
            if (this.client != null && log.isInfoEnabled()) {
                log.info("{} health indicator initialized", storageName());
            }
        } catch (Exception e) {
            log.warn("Failed to initialize {} client for health checks: {} - {}",
                    storageName(), e.getClass().getName(), e.getMessage());
            this.client = null;
        }
    }

    @Override
    public synchronized Health health() {
        if (client == null) {
            try {
                client = createClient();
            } catch (Exception e) {
                log.warn("Failed to reconnect {} client: {}", storageName(), e.getMessage());
            }
        }

        if (client == null) {
            return Health.down()
                    .withDetail("error", "No available " + storageName() + " connection")
                    .build();
        }

        try {
            long start = System.nanoTime();
            Health result = doHealthCheck(client);
            long pingMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            return Health.status(result.getStatus())
                    .withDetails(result.getDetails())
                    .withDetail("pingMs", pingMs)
                    .build();
        } catch (Exception e) {
            log.warn("{} health check failed: {}", storageName(), e.getMessage());
            closeClientSafely(client);
            client = null;
            return Health.down()
                    .withDetail("error", e.getClass().getSimpleName())
                    .withDetail("message", sanitizeMessage(e.getMessage()))
                    .build();
        }
    }

    @PreDestroy
    public synchronized void cleanup() {
        T c = this.client;
        if (c != null) {
            if (log.isInfoEnabled()) {
                log.info("Closing {} health indicator client", storageName());
            }
            closeClientSafely(c);
            this.client = null;
        }
    }

    @SuppressWarnings("java:S112") // SPI для разнородных storage backends
    protected abstract T createClient() throws Exception;

    @SuppressWarnings("java:S112") // SPI для разнородных storage backends
    protected abstract Health doHealthCheck(T client) throws Exception;

    protected abstract void closeClient(T client) throws IOException;

    protected abstract String storageName();

    protected String sanitizeMessage(String message) {
        return message != null ? message : "Unknown error";
    }

    private void closeClientSafely(T c) {
        try {
            closeClient(c);
        } catch (IOException e) {
            log.warn("Error closing {} client: {}", storageName(), e.getMessage());
        }
    }
}
