package com.onec.log.server.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@ConfigurationProperties(prefix = "onec.log.rate-limit")
@Validated
public class RateLimitProperties {

    private boolean enabled = false;

    @Min(value = 1, message = "capacity must be at least 1")
    private int capacity = 100;

    @Min(value = 1, message = "refillTokens must be at least 1")
    private int refillTokens = 100;

    private Duration refillPeriod = Duration.ofMinutes(1);

    @Min(value = 100, message = "cacheMaxSize must be at least 100")
    private int cacheMaxSize = 10_000;

    private Duration cacheExpireAfterAccess = Duration.ofMinutes(10);

    /**
     * Длина префикса, по которой группируются IPv6-клиенты при выборе bucket-а.
     *
     * <p>Один клиент обычно располагает целым {@code /64}, то есть без группировки может выдать
     * 2^64 различных ключей — лимит не сработает ни разу, а кеш bucket-ов вытеснит записи
     * легитимных клиентов. На IPv4 не влияет.
     */
    @Min(value = 1, message = "ipv6PrefixLength must be at least 1")
    @Max(value = 128, message = "ipv6PrefixLength must not exceed 128")
    private int ipv6PrefixLength = 64;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getCapacity() {
        return capacity;
    }

    public void setCapacity(int capacity) {
        this.capacity = capacity;
    }

    public int getRefillTokens() {
        return refillTokens;
    }

    public void setRefillTokens(int refillTokens) {
        this.refillTokens = refillTokens;
    }

    public Duration getRefillPeriod() {
        return refillPeriod;
    }

    public void setRefillPeriod(Duration refillPeriod) {
        this.refillPeriod = refillPeriod;
    }

    public int getCacheMaxSize() {
        return cacheMaxSize;
    }

    public void setCacheMaxSize(int cacheMaxSize) {
        this.cacheMaxSize = cacheMaxSize;
    }

    public Duration getCacheExpireAfterAccess() {
        return cacheExpireAfterAccess;
    }

    public void setCacheExpireAfterAccess(Duration cacheExpireAfterAccess) {
        this.cacheExpireAfterAccess = cacheExpireAfterAccess;
    }

    public int getIpv6PrefixLength() {
        return ipv6PrefixLength;
    }

    public void setIpv6PrefixLength(int ipv6PrefixLength) {
        this.ipv6PrefixLength = ipv6PrefixLength;
    }
}
