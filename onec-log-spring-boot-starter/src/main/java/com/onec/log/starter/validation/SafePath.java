package com.onec.log.starter.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Validates that a file path string does not contain path traversal sequences.
 *
 * <p>Rejects paths containing {@code ..} components that could be used to
 * access files outside the intended directory. Null and blank values
 * are considered valid (use {@code @NotBlank} to reject those).
 *
 * <p>Example usage:
 * <pre>
 * &#64;SafePath
 * &#64;NotBlank
 * private String storagesFile;
 * </pre>
 */
@Documented
@Constraint(validatedBy = SafePathValidator.class)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface SafePath {

    String message() default "must not contain path traversal sequences (..)";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    /**
     * If {@code true}, the path must point to an existing and readable file
     * or directory at validation time. Use only for fields that must exist
     * before application start.
     */
    boolean checkReadable() default false;

    /**
     * If {@code true}, the path must be writable at validation time.
     */
    boolean checkWritable() default false;

    /**
     * If {@code true}, the normalized path is additionally resolved through
     * {@code toRealPath()} (when the file exists) to guard against symlink
     * escapes. No-op for non-existent paths.
     */
    boolean resolveSymlinks() default false;
}
