package com.oldmermaidman.gomoku.backend.auth.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * The player plus their record, returned by {@code GET /api/v1/me}.
 *
 * <p>{@code email} is the confirmed address (absent when there is none),
 * {@code pendingEmail} the one still waiting for its confirmation code — with it the
 * profile screen knows that a code is on its way even after a restart.
 */
public record ProfileResponse(
        UUID id,
        String nickname,
        int rating,
        Instant createdAt,
        StatsResponse stats,
        String email,
        String pendingEmail) {
}