package com.onec.log.starter.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Validates that a string is a well-formed URL with an allowed scheme.
 *
 * <p>Supports standard URL schemes (http, https) as well as JDBC URLs
 * (e.g., {@code jdbc:clickhouse://host:8123/db}). Null and blank values
 * are considered valid (use {@code @NotBlank} to reject those).
 *
 * <p>Example usage:
 * <pre>
 * &#64;ValidUrl
 * private String url; // accepts http and https
 *
 * &#64;ValidUrl(schemes = {"jdbc"})
 * private String jdbcUrl; // accepts jdbc:* URLs
 * </pre>
 */
@Documented
@Constraint(validatedBy = ValidUrlValidator.class)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidUrl {

    String message() default "must be a valid URL with scheme: {schemes}";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    /**
     * Allowed URL schemes. Defaults to http and https.
     * For JDBC URLs, use {@code {"jdbc"}}.
     */
    String[] schemes() default {"http", "https"};

    /**
     * Whether the port may be omitted in a scheme-less {@code host:port} value.
     *
     * <p>Enable only for backends that define a default port, such as Logstash
     * ({@code LogstashNode.DEFAULT_PORT}). Left {@code false}, a scheme-less value without a port
     * is rejected — that is what keeps a bare hostname from passing as a valid URL for backends
     * where the port carries meaning.
     */
    boolean optionalPort() default false;
}
