package com.onec.log.server.validation;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Проверяет каждый элемент списка идентификаторов хранилищ по {@link StorageIdRules}.
 *
 * <p><b>Почему отдельный констрейнт, а не {@code List<@Pattern String>}.</b> Container element
 * constraint на аргументе дженерика в <b>record</b>-DTO приводит к
 * {@code TypeNotPresentException: Type E not present} при рефлективном разборе type-аннотации:
 * отказ проявляется не всегда, а в зависимости от того, что успело прогреться в JVM раньше, и
 * наружу выходит как 500 вместо 400. Констрейнт уровня поля таких type-аннотаций не требует и
 * ведёт себя одинаково в записях, рекордах и параметрах.
 *
 * <p>Наличие и непустоту списка обеспечивает {@code @NotEmpty}; {@code null}-элемент считается
 * допустимым — идентификатор хранилища необязателен, и ниже по стеку он значит «хранилище не
 * привязано».
 */
@Documented
@Constraint(validatedBy = StorageIdsValidator.class)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
public @interface ValidStorageIds {

    String message() default StorageIdRules.MESSAGE;

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
