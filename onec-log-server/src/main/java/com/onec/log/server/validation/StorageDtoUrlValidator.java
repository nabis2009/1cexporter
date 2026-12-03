package com.onec.log.server.validation;

import com.onec.log.server.dto.StorageDto;
import com.onec.log.starter.validation.StorageUrlRules;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/**
 * Реализация {@link ValidStorageUrl} для {@link StorageDto}.
 *
 * <p>Пустой {@code url} пропускается: обязательность поля обеспечивается ниже, в
 * {@code StorageService.validateRequiredFields}, и дублировать её здесь значило бы выдавать две
 * ошибки на одну причину. Неизвестный или отсутствующий {@code type} тоже пропускается — за него
 * отвечает {@code @Pattern} на самом поле.
 */
public class StorageDtoUrlValidator implements ConstraintValidator<ValidStorageUrl, StorageDto> {

    @Override
    public boolean isValid(StorageDto dto, ConstraintValidatorContext context) {
        if (dto == null || StorageUrlRules.isValid(dto.getType(), dto.getUrl())) {
            return true;
        }

        // Ошибку надо привязать к полю url, иначе она приедет на объект целиком и форма в UI
        // не подсветит проблемный ввод.
        context.disableDefaultConstraintViolation();
        context.buildConstraintViolationWithTemplate(StorageUrlRules.violationMessage(dto.getType()))
                .addPropertyNode("url")
                .addConstraintViolation();
        return false;
    }
}
