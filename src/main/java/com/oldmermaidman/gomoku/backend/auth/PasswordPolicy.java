package com.oldmermaidman.gomoku.backend.auth;

import java.nio.charset.StandardCharsets;

/**
 * The one password rule, shared by registration, the password reset and the password
 * change (TZ_BACKEND.md §9).
 *
 * <p>BCrypt hashes only the first 72 bytes: a longer password is silently truncated, and
 * two passwords with the same 72-byte prefix would open the same account. The upper
 * bound is therefore counted in bytes, not characters — 37 Cyrillic letters are 74 bytes
 * and are refused here (the client repeats the same rule in {@code AccountRules}).
 * The lower bound stays 8 characters: it is a policy about what a person can type, not
 * about what the hash can hold.
 */
public final class PasswordPolicy {

    public static final int MIN_CHARACTERS = 8;
    public static final int MAX_BYTES = 72;

    private PasswordPolicy() {
    }

    /** True when [password] has 8 characters at least and 72 UTF-8 bytes at most. */
    public static boolean valid(String password) {
        return password != null
                && password.length() >= MIN_CHARACTERS
                && password.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES;
    }
}