package com.onec.log.server.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Проверяет {@code url} с учётом {@code type} того же объекта.
 *
 * <p>Констрейнт классового уровня, потому что правило зависит от двух полей сразу. Набор схем и
 * необязательность порта берутся из {@link com.onec.log.starter.validation.StorageUrlRules} —
 * оттуда же, откуда их берёт валидация файлов конфигурации, чтобы UI и {@code application.yml}
 * не расходились.
 *
 * @see com.onec.log.starter.validation.ValidStorageConfig аналог для {@code OnecLog*Properties}
 */
@Documented
@Constraint(validatedBy = StorageDtoUrlValidator.class)
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidStorageUrl {

    String message() default "url does not match the storage type";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
