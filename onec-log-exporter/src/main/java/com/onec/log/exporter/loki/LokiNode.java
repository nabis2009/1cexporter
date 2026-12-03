package com.onec.log.exporter.loki;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.onec.log.exporter.auth.AbstractStorageNode;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.auth.BearerAuthConfigurable;
import com.onec.log.exporter.auth.ResponseTimeoutConfigurable;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

import java.time.Duration;

/**
 * Configuration for a Loki Push API endpoint.
 *
 * <p>Sensitive fields (bearerToken, password) are protected from leakage:
 * <ul>
 *   <li>Excluded from toString() via @ToString.Exclude</li>
 *   <li>Excluded from JSON serialization via @JsonProperty(WRITE_ONLY)</li>
 * </ul>
 */
@Getter
@Setter
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true, onlyExplicitlyIncluded = true)
@ToString(callSuper = true)
public class LokiNode extends AbstractStorageNode
        implements BearerAuthConfigurable, ResponseTimeoutConfigurable {

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @ToString.Exclude
    private String bearerToken;

    /**
     * Tenant ID for multi-tenant Loki (sent as X-Scope-OrgID header).
     * Required for Grafana Cloud and multi-tenant self-hosted Loki.
     */
    private String tenantId = "";

    /**
     * Connection timeout for establishing HTTP connection.
     * Defaults to 10 seconds.
     */
    private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;

    /**
     * Per-request deadline for a write to Loki.
     *
     * <p>{@code null} means "not configured" and falls back to {@code batchTimeout}. The default is
     * deliberately null rather than 30s: a non-null default is indistinguishable from an explicit 30s,
     * so anyone who had raised {@code batchTimeout} would silently have been cut back to 30s once this
     * field started being honoured.
     */
    private Duration responseTimeout;

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {

        private String host;
        private AuthenticationType authenticationType;
        private String bearerToken;
        private String userName;
        private String password;
        private String tenantId;
        private Boolean sslVerificationEnabled;
        private Duration connectTimeout;
        private Duration responseTimeout;

        private Builder() {
        }

        public Builder host(String host) {
            this.host = host;
            return this;
        }

        public Builder authenticationType(AuthenticationType authenticationType) {
            this.authenticationType = authenticationType;
            return this;
        }

        public Builder bearerToken(String bearerToken) {
            this.bearerToken = bearerToken;
            return this;
        }

        public Builder userName(String userName) {
            this.userName = userName;
            return this;
        }

        public Builder password(String password) {
            this.password = password;
            return this;
        }

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Builder sslVerificationEnabled(boolean sslVerificationEnabled) {
            this.sslVerificationEnabled = sslVerificationEnabled;
            return this;
        }

        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
            return this;
        }

        public Builder responseTimeout(Duration responseTimeout) {
            this.responseTimeout = responseTimeout;
            return this;
        }

        public LokiNode build() {
            var node = new LokiNode();
            node.setHost(host);
            node.setAuthenticationType(authenticationType);
            node.setUserName(userName);
            node.setPassword(password);
            node.setBearerToken(bearerToken);
            if (tenantId != null) {
                node.setTenantId(tenantId);
            }
            if (sslVerificationEnabled != null) {
                node.setSslVerificationEnabled(sslVerificationEnabled);
            }
            if (connectTimeout != null) {
                node.setConnectTimeout(connectTimeout);
            }
            if (responseTimeout != null) {
                node.setResponseTimeout(responseTimeout);
            }
            return node;
        }
    }
}
