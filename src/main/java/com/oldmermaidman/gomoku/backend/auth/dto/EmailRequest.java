package com.oldmermaidman.gomoku.backend.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Saves an email address on the profile.
 *
 * <p>The current password is required: the address is what a password reset is sent to,
 * so handing it over must cost more than a stolen session — otherwise a session thief
 * could redirect the reset to themselves and keep the account for good.
 *
 * <p>The address is stored only after the code sent to it is typed back
 * ({@code POST /me/email/confirm}).
 */
public record EmailRequest(

        @NotBlank
        @Email
        @Size(max = 254, message = "up to 254 characters")
        String email,

        @NotBlank
        @Size(max = 72, message = "up to 72 characters")
        String password) {
}