package com.onec.log.starter.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Class-level constraint for storage configuration inner classes in {@link com.onec.log.starter.OnecLogProperties}.
 *
 * <p>When {@code enabled} is {@code true} and no nodes are configured,
 * the {@code url} field must be present and valid. When {@code enabled} is {@code false},
 * the {@code url} field is not validated.
 *
 * <p>For ClickHouse, which has no nodes, the URL is always required when enabled.
 */
@Documented
@Constraint(validatedBy = ValidStorageConfigValidator.class)
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidStorageConfig {

    String message() default "url is required when storage is enabled and no nodes are configured";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    /**
     * Whether this storage supports a nodes list as an alternative to a single URL.
     * ClickHouse has no nodes concept, so this should be false.
     */
    boolean supportsNodes() default true;

    /**
     * Allowed URL schemes for this storage type.
     */
    String[] schemes() default {"http", "https"};

    /**
     * Whether the port may be omitted in a scheme-less {@code host:port} value.
     *
     * <p>Enable only for backends that define a default port, such as Logstash
     * ({@code LogstashNode.DEFAULT_PORT}). See {@link ValidUrl#optionalPort()}.
     */
    boolean optionalPort() default false;
}
