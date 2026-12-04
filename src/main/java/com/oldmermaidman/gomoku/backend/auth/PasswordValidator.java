package com.oldmermaidman.gomoku.backend.auth;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/**
 * Checks a password against {@link PasswordPolicy}.
 *
 * <p>{@code null} and blank are left to {@code @NotBlank} next to it: this validator only
 * answers the question "is it within the borders", so the two failures stay separate
 * messages on the same field instead of one swallowing the other.
 */
public class PasswordValidator implements ConstraintValidator<Password, String> {

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        return value == null || PasswordPolicy.valid(value);
    }
}