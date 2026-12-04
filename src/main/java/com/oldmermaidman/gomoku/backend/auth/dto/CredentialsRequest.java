package com.oldmermaidman.gomoku.backend.auth.dto;

import com.oldmermaidman.gomoku.backend.auth.Password;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/**
 * Registration and login have the same shape, so they share this request.
 *
 * <p>BCrypt only looks at the first 72 bytes of a password, hence the upper bound: a
 * longer password would silently be truncated and two different passwords would open
 * the same account. The bound is counted in UTF-8 bytes by {@link Password}; the error
 * lands under {@code details.password}, the field the client knows.
 */
public record CredentialsRequest(

        @NotBlank
        @Pattern(regexp = "^[A-Za-z0-9_-]{3,24}$", message = "3-24 letters, digits, '_' or '-'")
        String nickname,

        @NotBlank
        @Password
        String password) {
}