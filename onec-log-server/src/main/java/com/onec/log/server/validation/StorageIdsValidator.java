package com.onec.log.server.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

import java.util.List;
import java.util.regex.Pattern;

/** Проверяет элементы списка идентификаторов хранилищ. Пустой список и {@code null} пропускает. */
public class StorageIdsValidator implements ConstraintValidator<ValidStorageIds, List<String>> {

    private static final Pattern SEPARATOR_FREE = Pattern.compile(StorageIdRules.SEPARATOR_FREE);

    @Override
    public boolean isValid(List<String> value, ConstraintValidatorContext context) {
        if (value == null) {
            return true;
        }
        for (String storageId : value) {
            if (storageId != null && !SEPARATOR_FREE.matcher(storageId).matches()) {
                return false;
            }
        }
        return true;
    }
}
