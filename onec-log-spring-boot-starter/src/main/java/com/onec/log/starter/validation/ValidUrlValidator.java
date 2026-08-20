package com.onec.log.starter.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Validates URL strings for correct format and allowed schemes.
 *
 * <p>Handles both standard URLs (http, https) and JDBC URLs (jdbc:subprotocol://...).
 * For JDBC URLs, the "jdbc:" prefix is stripped and the remainder is parsed as a standard URI.
 *
 * <p>Null and blank values are considered valid to allow optional fields.
 */
public class ValidUrlValidator implements ConstraintValidator<ValidUrl, String> {

    private Set<String> allowedSchemes;
    private boolean optionalPort;

    @Override
    public void initialize(ValidUrl annotation) {
        // LinkedHashSet, not Set.of: the scheme list is joined into the violation message, and the
        // iteration order of an immutable set is randomised per JVM run (SALT). Declaration order
        // keeps that message stable between restarts.
        this.allowedSchemes = new LinkedHashSet<>(List.of(annotation.schemes()));
        this.optionalPort = annotation.optionalPort();
    }

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        if (value == null || value.isBlank()) {
            return true;
        }

        return isValidUrl(value, allowedSchemes, optionalPort);
    }

    /**
     * Validates a URL string against the given set of allowed schemes.
     * Can be called directly without a Bean Validation context.
     *
     * @param url            the URL string to validate
     * @param allowedSchemes the set of allowed schemes (e.g., "http", "https", "jdbc", "tcp")
     * @param optionalPort   whether a scheme-less {@code host:port} value may omit the port
     * @return true if the URL is valid
     */
    static boolean isValidUrl(String url, Set<String> allowedSchemes, boolean optionalPort) {
        if (allowedSchemes.contains("jdbc") && url.toLowerCase(Locale.ROOT).startsWith("jdbc:")) {
            return isValidJdbcUrl(url);
        }
        if (allowedSchemes.contains("tcp")) {
            // tcp://host:port is accepted as well: LogstashNode.stripScheme drops any scheme before
            // connecting, so rejecting the explicit form would be stricter than the runtime.
            String hostPort = stripTcpScheme(url);
            if (!hostPort.contains("://")) {
                return isValidHostPort(hostPort, optionalPort);
            }
        }
        var standardSchemes = allowedSchemes.stream()
                .filter(s -> !"jdbc".equals(s) && !"tcp".equals(s))
                .collect(Collectors.toSet());
        if (!standardSchemes.isEmpty()) {
            return isValidStandardUrl(url, standardSchemes);
        }
        // Only jdbc/tcp is allowed but url doesn't match — reject
        return false;
    }

    private static String stripTcpScheme(String value) {
        return value.toLowerCase(Locale.ROOT).startsWith("tcp://") ? value.substring(6) : value;
    }

    private static boolean isValidHostPort(String value, boolean optionalPort) {
        if (value.isBlank() || containsWhitespace(value) || value.indexOf('/') >= 0) {
            return false;
        }
        // IPv6 bracket notation: [::1]:5044
        if (value.startsWith("[")) {
            int closeBracket = value.indexOf(']');
            if (closeBracket <= 1) {
                return false;
            }
            if (closeBracket == value.length() - 1) {
                return optionalPort; // [::1] — port omitted, LogstashNode falls back to DEFAULT_PORT
            }
            if (value.charAt(closeBracket + 1) != ':') {
                return false;
            }
            return isValidPort(value.substring(closeBracket + 2));
        }
        // Standard: hostname[:port]
        int colonIndex = value.lastIndexOf(':');
        if (colonIndex < 0) {
            return optionalPort;
        }
        if (colonIndex == 0) {
            return false;
        }
        // A colon left in the host part means an unbracketed IPv6 literal such as "::1", which would
        // otherwise parse as host ":" plus port "1". docs require brackets for IPv6.
        if (value.lastIndexOf(':', colonIndex - 1) >= 0) {
            return false;
        }
        return isValidPort(value.substring(colonIndex + 1));
    }

    private static boolean isValidPort(String portStr) {
        if (portStr.isEmpty()) {
            return false; // trailing colon without a port, e.g. "localhost:"
        }
        try {
            int port = Integer.parseInt(portStr);
            return port > 0 && port <= 65535;
        } catch (NumberFormatException _) {
            return false;
        }
    }

    private static boolean containsWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isWhitespace(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isValidStandardUrl(String value, Set<String> allowedSchemes) {
        try {
            var uri = new URI(value);
            String scheme = uri.getScheme();
            if (scheme == null || !allowedSchemes.contains(scheme.toLowerCase(Locale.ROOT))) {
                return false;
            }
            return uri.getHost() != null && !uri.getHost().isBlank();
        } catch (URISyntaxException _) {
            return false;
        }
    }

    private static boolean isValidJdbcUrl(String value) {
        if (!value.toLowerCase(Locale.ROOT).startsWith("jdbc:")) {
            return false;
        }
        String remainder = value.substring(5); // strip "jdbc:"
        try {
            var uri = new URI(remainder);
            if (uri.getScheme() == null || uri.getScheme().isBlank()) {
                return false;
            }
            // Standard JDBC: jdbc:clickhouse://host or jdbc:ch://host
            if (uri.getHost() != null && !uri.getHost().isBlank()) {
                return true;
            }
            // Nested-scheme JDBC: jdbc:ch:https://host or jdbc:clickhouse:https://host
            // URI parses "ch:https://host/db" as opaque — strip sub-protocol and re-parse
            int schemeEnd = remainder.indexOf(':');
            if (schemeEnd > 0 && schemeEnd < remainder.length() - 1) {
                var innerUri = new URI(remainder.substring(schemeEnd + 1));
                return innerUri.getHost() != null && !innerUri.getHost().isBlank();
            }
            return false;
        } catch (URISyntaxException _) {
            return false;
        }
    }
}
