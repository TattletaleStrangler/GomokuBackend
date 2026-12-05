package com.oldmermaidman.gomoku.backend.moderation.web;

import com.oldmermaidman.gomoku.backend.auth.VerificationCodeRepository;
import com.oldmermaidman.gomoku.backend.moderation.AdminService;
import com.oldmermaidman.gomoku.backend.telemetry.TelemetryService;
import org.springframework.stereotype.Component;
import org.springframework.ui.Model;

import java.time.Duration;
import java.time.Instant;

/**
 * The counters in the panel's navigation bar: open reports, errors and crashes of the
 * day, live confirmation codes.
 *
 * <p>It lives on its own so every page of the panel — the backup page included — shows
 * the same numbers without copying the queries into each controller.
 */
@Component
public class AdminCounters {

    private final AdminService admin;
    private final TelemetryService telemetry;
    private final VerificationCodeRepository codes;

    public AdminCounters(
            AdminService admin,
            TelemetryService telemetry,
            VerificationCodeRepository codes) {
        this.admin = admin;
        this.telemetry = telemetry;
        this.codes = codes;
    }

    public void add(Model model) {
        Instant dayAgo = Instant.now().minus(Duration.ofDays(1));
        model.addAttribute("openReports", admin.openReports());
        model.addAttribute("errorsToday", telemetry.serverErrorsSince(dayAgo));
        model.addAttribute("crashesToday", telemetry.crashesSince(dayAgo));
        model.addAttribute("codesLive", codes.countByExpiresAtAfter(Instant.now()));
    }
}
