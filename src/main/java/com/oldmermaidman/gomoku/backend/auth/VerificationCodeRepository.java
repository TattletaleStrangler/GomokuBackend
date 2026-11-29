package com.oldmermaidman.gomoku.backend.auth;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface VerificationCodeRepository extends JpaRepository<VerificationCode, UUID> {

    /** The code waiting for this account and purpose, the newest one first. */
    Optional<VerificationCode> findTopByUserIdAndPurposeOrderByCreatedAtDesc(
            UUID userId, VerificationPurpose purpose);

    /**
     * The pending address of the account, if it has not expired — what the profile
     * shows so the client knows a code is on its way.
     */
    Optional<VerificationCode> findTopByUserIdAndPurposeAndExpiresAtAfter(
            UUID userId, VerificationPurpose purpose, Instant now);

    /** Issuing a new code replaces the previous one, so there is never a choice. */
    void deleteByUserIdAndPurpose(UUID userId, VerificationPurpose purpose);

    /** Codes nobody used; they are worthless once the window has passed. */
    List<VerificationCode> findByExpiresAtBefore(Instant instant);

    /** What the admin panel shows: the codes that are still usable. */
    List<VerificationCode> findByExpiresAtAfter(Instant instant);

    /** How many codes the admin panel may currently show. */
    long countByExpiresAtAfter(Instant instant);
}