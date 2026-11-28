package com.oldmermaidman.gomoku.backend.game.dto;

import jakarta.validation.constraints.NotNull;

/** The opponent's answer to a rematch offer (FEATURES.md). */
public record RematchDecisionRequest(@NotNull Boolean accept) {
}
