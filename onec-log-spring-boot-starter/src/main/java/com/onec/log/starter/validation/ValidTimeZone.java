package com.onec.log.starter.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Validates that a string is either empty (meaning system default timezone)
 * or a valid {@link java.time.ZoneId} identifier.
 *
 * <p>Null values are considered valid (use {@code @NotNull} to reject those).
 * Empty and blank strings are considered valid and represent the system default timezone.
 *
 * <p>Example usage:
 * <pre>
 * &#64;ValidTimeZone
 * private String timeZone = "";
 * </pre>
 */
@Documented
@Constraint(validatedBy = ValidTimeZoneValidator.class)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidTimeZone {

    String message() default "must be a valid timezone identifier (e.g., 'Europe/Moscow', 'UTC', '+03:00')";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
