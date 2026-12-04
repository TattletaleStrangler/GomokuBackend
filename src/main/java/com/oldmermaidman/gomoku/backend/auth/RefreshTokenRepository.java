package com.oldmermaidman.gomoku.backend.auth;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface RefreshTokenRepository extends JpaRepository<RefreshToken, UUID> {

    Optional<RefreshToken> findByTokenHash(String tokenHash);

    /**
     * Ends every open session of a user: on logout everywhere and on deletion.
     *
     * <p>Deliberately without {@code clearAutomatically}: clearing the persistence
     * context would throw away pending changes of the caller's transaction (for
     * example the pending anonymisation of a user being deleted).
     */
    @Modifying
    @Query("update RefreshToken t set t.revokedAt = :now where t.userId = :userId and t.revokedAt is null")
    int revokeAllForUser(@Param("userId") UUID userId, @Param("now") Instant now);

    /**
     * Ends every open session of a user except [keepId] — the password change keeps the
     * device it was made from signed in while every other one is thrown out.
     */
    @Modifying
    @Query("update RefreshToken t set t.revokedAt = :now"
            + " where t.userId = :userId and t.revokedAt is null and t.id <> :keepId")
    int revokeAllForUserExcept(
            @Param("userId") UUID userId,
            @Param("keepId") UUID keepId,
            @Param("now") Instant now);
}