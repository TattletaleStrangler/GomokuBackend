package com.oldmermaidman.gomoku.backend.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/** The six digits the player received by email (or from the admin panel). */
public record ConfirmCodeRequest(

        @NotBlank
        @Pattern(regexp = "[0-9]{6}", message = "six digits")
        String code) {
}