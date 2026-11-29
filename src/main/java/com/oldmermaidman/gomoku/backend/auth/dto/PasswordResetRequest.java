package com.oldmermaidman.gomoku.backend.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Asks for a password reset code.
 *
 * <p>Open (no token): the caller is locked out of the account by definition. The answer
 * is always the same — 204, code or no code — so the endpoint cannot be used to find out
 * which nicknames exist or which address belongs to whom; the code only goes out when
 * both match what the server stores.
 */
public record PasswordResetRequest(

        @NotBlank
        @Pattern(regexp = "^[A-Za-z0-9_-]{3,24}$", message = "3-24 letters, digits, '_' or '-'")
        String nickname,

        @NotBlank
        @Email
        @Size(max = 254, message = "up to 254 characters")
        String email) {
}