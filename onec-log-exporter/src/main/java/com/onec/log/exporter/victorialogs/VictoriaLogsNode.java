package com.onec.log.exporter.victorialogs;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.onec.log.exporter.auth.AbstractStorageNode;
import com.onec.log.exporter.auth.AuthenticationType;
import com.onec.log.exporter.auth.BearerAuthConfigurable;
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
public class VictoriaLogsNode extends AbstractStorageNode implements BearerAuthConfigurable {

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_RESPONSE_TIMEOUT = Duration.ofSeconds(30);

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
     * Response timeout for waiting for VictoriaLogs response.
     * Defaults to 30 seconds.
     */
    private Duration responseTimeout = DEFAULT_RESPONSE_TIMEOUT;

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
