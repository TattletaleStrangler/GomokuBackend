package com.oldmermaidman.gomoku.backend.auth;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The password border of {@link PasswordPolicy}, as a field constraint.
 *
 * <p>A plain {@code @AssertTrue} on a record method would report the error under a
 * made-up property ({@code passwordAcceptable}), while the API contract names the field
 * in {@code details} — the client and the tests read {@code details.password}. A
 * field-level constraint keeps the property path honest.
 */
@Documented
@Constraint(validatedBy = PasswordValidator.class)
@Target({
        ElementType.RECORD_COMPONENT,
        ElementType.FIELD,
        ElementType.METHOD,
        ElementType.PARAMETER,
        ElementType.ANNOTATION_TYPE,
})
@Retention(RetentionPolicy.RUNTIME)
public @interface Password {

    String message() default "8 characters minimum, 72 UTF-8 bytes maximum";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}