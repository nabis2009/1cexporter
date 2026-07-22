package com.onec.log.starter.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

import java.time.DateTimeException;
import java.time.ZoneId;

/**
 * Validates that a string is a valid {@link ZoneId} identifier.
 *
 * <p>Null and blank values are considered valid (empty string means
 * "use system default timezone"). Any non-blank value must be parseable
 * by {@link ZoneId#of(String)}.
 */
public class ValidTimeZoneValidator implements ConstraintValidator<ValidTimeZone, String> {

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        if (value == null || value.isBlank()) {
            return true;
        }
        try {
            ZoneId.of(value);
            return true;
        } catch (DateTimeException _) {
            return false;
        }
    }
}
