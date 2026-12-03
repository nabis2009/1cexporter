package com.onec.log.starter.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Class-level constraint: the retry pause ceiling is not below the base pause.
 *
 * <p>A ceiling below the base would make the very first pause shorter than
 * {@code restart-delay-sec}. Equal values are valid and disable the growth of the pause.
 */
@Documented
@Constraint(validatedBy = ValidRetryPauseBoundsValidator.class)
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidRetryPauseBounds {

    String message() default "maxRestartDelaySec must not be less than restartDelaySec";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
