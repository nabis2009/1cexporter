package com.onec.log.starter.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/**
 * Validates {@link ValidRetryPauseBounds}: {@code maxRestartDelaySec >= restartDelaySec}.
 *
 * <p>Null is valid (use {@code @NotNull} to reject it). Each value's own lower bound is checked by
 * its {@code @Min}, not here.
 */
public class ValidRetryPauseBoundsValidator
        implements ConstraintValidator<ValidRetryPauseBounds, RetryPauseBounds> {

    @Override
    public boolean isValid(RetryPauseBounds value, ConstraintValidatorContext context) {
        return value == null || value.getMaxRestartDelaySec() >= value.getRestartDelaySec();
    }
}
