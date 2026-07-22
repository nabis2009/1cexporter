package com.onec.log.exporter.logstash;

import com.onec.log.exporter.auth.AbstractStorageNode;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

import java.time.Duration;

/**
 * Configuration for a Logstash TCP input endpoint.
 *
 * <p>The {@code host} field uses the format {@code hostname:port} (not a URL).
 * If the port is omitted, the default port 5044 is used.
 */
@Getter
@Setter
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true, onlyExplicitlyIncluded = true)
@ToString(callSuper = true)
public class LogstashNode extends AbstractStorageNode {

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_SOCKET_TIMEOUT = Duration.ofSeconds(30);
    public static final int DEFAULT_PORT = 5044;

    private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;

    private Duration socketTimeout = DEFAULT_SOCKET_TIMEOUT;

    public String getHostName() {
        String normalized = stripScheme(getHost());
        if (normalized.isEmpty()) {
            return "";
        }
        // IPv6 bracket notation: [::1]:5044
        if (normalized.startsWith("[")) {
            int closeBracket = normalized.indexOf(']');
            if (closeBracket > 0) {
                return normalized.substring(1, closeBracket);
            }
            return normalized.substring(1);
        }
        int colonIndex = normalized.lastIndexOf(':');
        return colonIndex > 0 ? normalized.substring(0, colonIndex) : normalized;
    }

    public int getPort() {
        String normalized = stripScheme(getHost());
        if (normalized.isEmpty()) {
            return DEFAULT_PORT;
        }
        // IPv6 bracket notation: [::1]:5044
        if (normalized.startsWith("[")) {
            int closeBracket = normalized.indexOf(']');
            if (closeBracket > 0 && closeBracket + 1 < normalized.length()
                    && normalized.charAt(closeBracket + 1) == ':') {
                return parsePortOrDefault(normalized.substring(closeBracket + 2));
            }
            return DEFAULT_PORT;
        }
        int colonIndex = normalized.lastIndexOf(':');
        if (colonIndex > 0 && colonIndex < normalized.length() - 1) {
            return parsePortOrDefault(normalized.substring(colonIndex + 1));
        }
        return DEFAULT_PORT;
    }

    private static int parsePortOrDefault(String portStr) {
        try {
            return Integer.parseInt(portStr);
        } catch (NumberFormatException _) {
            return DEFAULT_PORT;
        }
    }

    private static String stripScheme(String host) {
        if (host == null || host.isBlank()) {
            return "";
        }
        int schemeEnd = host.indexOf("://");
        return schemeEnd >= 0 ? host.substring(schemeEnd + 3) : host;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {

        private String host;
        private Boolean sslVerificationEnabled;
        private Duration connectTimeout;
        private Duration socketTimeout;

        private Builder() {
        }

        public Builder host(String host) {
            this.host = host;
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

        public Builder socketTimeout(Duration socketTimeout) {
            this.socketTimeout = socketTimeout;
            return this;
        }

        public LogstashNode build() {
            var node = new LogstashNode();
            node.setHost(host);
            if (sslVerificationEnabled != null) {
                node.setSslVerificationEnabled(sslVerificationEnabled);
            }
            if (connectTimeout != null) {
                node.setConnectTimeout(connectTimeout);
            }
            if (socketTimeout != null) {
                node.setSocketTimeout(socketTimeout);
            }
            return node;
        }
    }
}
