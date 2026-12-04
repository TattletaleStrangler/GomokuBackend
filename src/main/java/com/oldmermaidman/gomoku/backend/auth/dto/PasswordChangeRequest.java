package com.oldmermaidman.gomoku.backend.auth.dto;

import com.oldmermaidman.gomoku.backend.auth.Password;
import jakarta.validation.constraints.NotBlank;

/**
 * Changes the password of a signed-in account (TZ_BACKEND.md §7).
 *
 * <p>The current password is required: an access token alone (a stolen session) must not
 * be enough to lock the owner out of the account. The refresh token of the device making
 * the change is optional — when it is sent, that session survives and every other one is
 * ended, so the player is not thrown out of the screen they are using.
 *
 * <p>Same borders as {@link CredentialsRequest}: 8 characters at least and 72 UTF-8
 * bytes at most ({@link Password}), the upper bound being what BCrypt reads.
 */
public record PasswordChangeRequest(

        @NotBlank
        String currentPassword,

        @NotBlank
        @Password
        String newPassword,

        /** The caller's own refresh token; null or blank revokes every session. */
        String refreshToken) {
}
