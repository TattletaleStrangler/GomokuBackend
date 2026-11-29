package com.oldmermaidman.gomoku.backend.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Replaces the password with the code from the email.
 *
 * <p>An unknown nickname, a wrong code and an expired code are all answered with the
 * same error, so the endpoint tells an attacker nothing about the account.
 * A successful reset revokes every refresh token of that account: the sessions of the
 * old password are gone with it.
 */
public record PasswordResetConfirmRequest(

        @NotBlank
        @Pattern(regexp = "^[A-Za-z0-9_-]{3,24}$", message = "3-24 letters, digits, '_' or '-'")
        String nickname,

        @NotBlank
        @Pattern(regexp = "[0-9]{6}", message = "six digits")
        String code,

        @NotBlank
        @Size(min = 8, max = 72, message = "8-72 characters")
        String newPassword) {
}