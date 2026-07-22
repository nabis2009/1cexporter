package com.onec.log.starter.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

import java.net.URI;
import java.net.URISyntaxException;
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

    @Override
    public void initialize(ValidUrl annotation) {
        this.allowedSchemes = Set.of(annotation.schemes());
    }

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        if (value == null || value.isBlank()) {
            return true;
        }

        return isValidUrl(value, allowedSchemes);
    }

    /**
     * Validates a URL string against the given set of allowed schemes.
     * Can be called directly without a Bean Validation context.
     *
     * @param url            the URL string to validate
     * @param allowedSchemes the set of allowed schemes (e.g., "http", "https", "jdbc")
     * @return true if the URL is valid
     */
    static boolean isValidUrl(String url, Set<String> allowedSchemes) {
        if (allowedSchemes.contains("jdbc") && url.toLowerCase(Locale.ROOT).startsWith("jdbc:")) {
            return isValidJdbcUrl(url);
        }
        // TCP-style host:port without scheme (e.g. "localhost:5044")
        if (allowedSchemes.contains("tcp") && !url.contains("://")) {
            return isValidHostPort(url);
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

    private static boolean isValidHostPort(String value) {
        if (value.isBlank()) {
            return false;
        }
        // IPv6 bracket notation: [::1]:5044
        if (value.startsWith("[")) {
            int closeBracket = value.indexOf(']');
            if (closeBracket <= 1) {
                return false;
            }
            if (closeBracket == value.length() - 1) {
                return false; // [::1] without port — port is required
            }
            return closeBracket + 1 < value.length() && value.charAt(closeBracket + 1) == ':';
        }
        // Standard: hostname:port (port is required for TCP-style URLs)
        int colonIndex = value.lastIndexOf(':');
        if (colonIndex <= 0) {
            return false;
        }
        String portStr = value.substring(colonIndex + 1);
        try {
            int port = Integer.parseInt(portStr);
            return port > 0 && port <= 65535;
        } catch (NumberFormatException _) {
            return false;
        }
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
