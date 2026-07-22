package com.onec.log.starter.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

import java.util.Set;

/**
 * Validates storage configuration classes implementing {@link StorageConfig}.
 *
 * <p>Validation rules:
 * <ul>
 *   <li>If {@code enabled} is false — always valid (skip all checks)</li>
 *   <li>If {@code enabled} is true and nodes are available and non-empty — valid without URL</li>
 *   <li>If {@code enabled} is true and no nodes (or empty) — URL must be non-blank and well-formed</li>
 * </ul>
 */
public class ValidStorageConfigValidator implements ConstraintValidator<ValidStorageConfig, StorageConfig> {

    private boolean supportsNodes;
    private Set<String> allowedSchemes;

    @Override
    public void initialize(ValidStorageConfig annotation) {
        this.supportsNodes = annotation.supportsNodes();
        this.allowedSchemes = Set.of(annotation.schemes());
    }

    @Override
    public boolean isValid(StorageConfig value, ConstraintValidatorContext context) {
        if (value == null) {
            return true;
        }

        if (!value.isEnabled()) {
            return true;
        }

        if (supportsNodes && hasNonEmptyNodes(value)) {
            return true;
        }

        String url = value.getUrl();
        if (url == null || url.isBlank()) {
            addViolation(context, "url", "url is required when storage is enabled");
            return false;
        }

        if (!ValidUrlValidator.isValidUrl(url, allowedSchemes)) {
            addViolation(context, "url",
                    "url must be a valid URL with scheme: " + String.join(", ", allowedSchemes));
            return false;
        }

        return true;
    }

    private static boolean hasNonEmptyNodes(StorageConfig value) {
        if (value instanceof NodeAwareStorageConfig<?> nodeAware) {
            return nodeAware.getNodes() != null && !nodeAware.getNodes().isEmpty();
        }
        return false;
    }

    private static void addViolation(ConstraintValidatorContext context, String property, String message) {
        context.disableDefaultConstraintViolation();
        context.buildConstraintViolationWithTemplate(message)
                .addPropertyNode(property)
                .addConstraintViolation();
    }
}
