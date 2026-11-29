package com.oldmermaidman.gomoku.backend.auth;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * One issued code (table {@code verification_codes}): confirming a saved email or
 * replacing a forgotten password.
 *
 * <p>One row per purpose per account — a new code replaces the previous one, so there
 * is never a question of which code is the current one. It expires after
 * {@code CODE_TTL} and is dropped after {@code CODE_MAX_ATTEMPTS} wrong answers.
 */
@Entity
@Table(name = "verification_codes")
public class VerificationCode {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "purpose", nullable = false, length = 16)
    private VerificationPurpose purpose;

    /** Six digits, as issued. */
    @Column(name = "code", nullable = false, length = 6)
    private String code;

    /** The address waiting for confirmation; null when the purpose is {@link #RESET}. */
    @Column(name = "email", length = 254)
    private String email;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** For JPA only. */
    protected VerificationCode() {
    }

    public VerificationCode(
            UUID userId,
            VerificationPurpose purpose,
            String code,
            String email,
            Instant expiresAt,
            Instant createdAt) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.purpose = purpose;
        this.code = code;
        this.email = email;
        this.attempts = 0;
        this.expiresAt = expiresAt;
        this.createdAt = createdAt;
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public VerificationPurpose getPurpose() {
        return purpose;
    }

    public String getCode() {
        return code;
    }

    public String getEmail() {
        return email;
    }

    public int getAttempts() {
        return attempts;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    /** Expired codes are dead: the window is closed and the code must be re-requested. */
    public boolean isExpired(Instant now) {
        return !now.isBefore(expiresAt);
    }

    public void countAttempt() {
        this.attempts++;
    }
}