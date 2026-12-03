package com.onec.log.exporter.victorialogs;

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
 * Configuration for a VictoriaLogs endpoint.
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
public class VictoriaLogsNode extends AbstractStorageNode
        implements BearerAuthConfigurable, ResponseTimeoutConfigurable {

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @ToString.Exclude
    private String bearerToken;

    /**
     * AccountID for multi-tenant VictoriaLogs (sent as AccountID header).
     */
    private String accountId = "";

    /**
     * ProjectID for multi-tenant VictoriaLogs (sent as ProjectID header).
     */
    private String projectId = "";

    /**
     * Connection timeout for establishing HTTP connection.
     * Defaults to 10 seconds.
     */
    private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;

    /**
     * Per-request deadline for a write to VictoriaLogs.
     *
     * <p>{@code null} means "not configured" and falls back to {@code batchTimeout}. The default is
     * deliberately null rather than 30s: a non-null default is indistinguishable from an explicit 30s,
     * so anyone who had raised {@code batchTimeout} would silently have been cut back to 30s once this
     * field started being honoured.
     */
    private Duration responseTimeout;

    /**
     * Constructor with essential fields, default timeouts and SSL verification enabled.
     */
    public VictoriaLogsNode(String host, AuthenticationType authenticationType,
                            String bearerToken, String userName, String password,
                            String accountId, String projectId) {
        setHost(host);
        setAuthenticationType(authenticationType);
        setUserName(userName);
        setPassword(password);
        this.bearerToken = bearerToken;
        this.accountId = accountId != null ? accountId : "";
        this.projectId = projectId != null ? projectId : "";
    }
}
