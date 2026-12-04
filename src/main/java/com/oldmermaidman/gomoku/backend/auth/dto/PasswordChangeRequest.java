package com.oldmermaidman.gomoku.backend.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Changes the password of a signed-in account (TZ_BACKEND.md §7).
 *
 * <p>The current password is required: an access token alone (a stolen session) must not
 * be enough to lock the owner out of the account. The refresh token of the device making
 * the change is optional — when it is sent, that session survives and every other one is
 * ended, so the player is not thrown out of the screen they are using.
 *
 * <p>Same borders as {@link CredentialsRequest}: 8–72 characters, the upper bound being
 * what BCrypt actually reads.
 */
public record PasswordChangeRequest(

        @NotBlank
        String currentPassword,

        @NotBlank
        @Size(min = 8, max = 72, message = "8-72 characters")
        String newPassword,

        /** The caller's own refresh token; null or blank revokes every session. */
        String refreshToken) {
}
