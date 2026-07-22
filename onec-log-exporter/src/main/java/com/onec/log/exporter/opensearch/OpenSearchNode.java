package com.onec.log.exporter.opensearch;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.onec.log.exporter.auth.AbstractStorageNode;
import com.onec.log.exporter.auth.ApiKeyAuthConfigurable;
import com.onec.log.exporter.auth.AuthenticationType;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

/**
 * Configuration for an OpenSearch cluster node.
 *
 * <p>Sensitive fields (apiKey, password) are protected from leakage:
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
public class OpenSearchNode extends AbstractStorageNode implements ApiKeyAuthConfigurable {

    private String id;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @ToString.Exclude
    private String apiKey;

    /**
     * Full constructor with all fields.
     */
    public OpenSearchNode(String host, AuthenticationType authenticationType, String id,
                          String apiKey, String userName, String password, boolean sslVerificationEnabled) {
        setHost(host);
        setAuthenticationType(authenticationType);
        setUserName(userName);
        setPassword(password);
        setSslVerificationEnabled(sslVerificationEnabled);
        this.id = id;
        this.apiKey = apiKey;
    }

    /**
     * Constructor for backward compatibility (SSL verification enabled by default).
     */
    public OpenSearchNode(String host, AuthenticationType authenticationType, String id,
                          String apiKey, String userName, String password) {
        this(host, authenticationType, id, apiKey, userName, password, true);
    }
}
