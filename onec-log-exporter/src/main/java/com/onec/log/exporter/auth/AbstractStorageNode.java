package com.onec.log.exporter.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

/**
 * Base class for all storage node configurations.
 *
 * <p>Consolidates fields common to every storage backend node:
 * host, authentication type, username, password, and SSL verification flag.
 *
 * <p>Sensitive fields (password) are protected from leakage:
 * <ul>
 *   <li>Excluded from toString() via @ToString.Exclude</li>
 *   <li>Excluded from JSON serialization via @JsonProperty(WRITE_ONLY)</li>
 * </ul>
 */
@Getter
@Setter
@NoArgsConstructor
@EqualsAndHashCode(of = "host")
@ToString
public abstract class AbstractStorageNode implements AuthConfigurable {

    private String host;

    private AuthenticationType authenticationType;

    private String userName;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @ToString.Exclude
    private String password;

    /**
     * Whether SSL certificate verification is enabled.
     * When false, accepts any certificate (insecure, for development/testing only).
     * Defaults to true for production security.
     */
    private boolean sslVerificationEnabled = true;

    /**
     * Path to a custom truststore file (PEM, JKS, or PKCS12) for SSL connections.
     * When set, the SSL context will trust certificates from this store
     * instead of the JVM default truststore.
     */
    private String truststorePath;

    /**
     * Password for the custom truststore file.
     * For PKCS12 files, defaults to empty if null.
     * For JKS files, defaults to "changeit" if null.
     * Ignored for PEM files.
     */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @ToString.Exclude
    private String truststorePassword;
}
