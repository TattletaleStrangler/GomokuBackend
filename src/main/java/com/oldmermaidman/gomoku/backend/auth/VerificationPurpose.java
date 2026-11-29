package com.oldmermaidman.gomoku.backend.auth;

/**
 * Why a short-lived code was issued (table {@code verification_codes}).
 *
 * <p>Both flows are the same shape — six digits, ten minutes, five wrong answers and
 * the code is gone — only what happens afterwards differs.
 */
public enum VerificationPurpose {

    /** Confirms a saved email address, which then goes to {@code users.email}. */
    EMAIL,

    /** Confirms the owner of the address and allows replacing the password. */
    RESET
}