package com.oldmermaidman.gomoku.backend.moderation.web;

import com.oldmermaidman.gomoku.backend.auth.VerificationCode;
import com.oldmermaidman.gomoku.backend.auth.VerificationCodeRepository;
import com.oldmermaidman.gomoku.backend.game.MoveEntity;
import com.oldmermaidman.gomoku.backend.moderation.ActionKind;
import com.oldmermaidman.gomoku.backend.user.UserRepository;
import com.oldmermaidman.gomoku.backend.moderation.AdminService;
import com.oldmermaidman.gomoku.backend.moderation.ReportStatus;
import com.oldmermaidman.gomoku.backend.telemetry.TelemetryService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The admin panel (FEATURES.md, B4): server-rendered pages behind a session login.
 *
 * <p>It is deliberately small: a queue of reports with the context needed to judge them,
 * the same for server errors and client crashes, and one form that applies a decision.
 * Everything it changes is recorded in {@code admin_actions}.
 */
@Controller
@RequestMapping("/admin")
public class AdminWebController {

    private final AdminService admin;
    private final TelemetryService telemetry;
    private final VerificationCodeRepository codes;
    private final UserRepository users;

    public AdminWebController(
            AdminService admin,
            TelemetryService telemetry,
            VerificationCodeRepository codes,
            UserRepository users) {
        this.admin = admin;
        this.telemetry = telemetry;
        this.codes = codes;
        this.users = users;
    }

    /** One live code, with the nickname spelled out for the table. */
    private record CodeRow(String nickname, String purpose, String email, String code, int attempts, Instant expiresAt) {
    }

    @GetMapping("/login")
    public String login() {
        return "admin/login";
    }

    @GetMapping
    public String home() {
        return "redirect:/admin/reports";
    }

    @GetMapping("/reports")
    public String reports(@RequestParam(required = false) ReportStatus status, Model model) {
        model.addAttribute("rows", admin.queue(status));
        model.addAttribute("status", status);
        model.addAttribute("statuses", ReportStatus.values());
        addCounters(model);
        return "admin/reports";
    }

    @GetMapping("/reports/{id}")
    public String report(@PathVariable UUID id, Model model) {
        var card = admin.card(id);
        model.addAttribute("card", card);
        model.addAttribute("moveLabels", labels(card.moves()));
        model.addAttribute("actions", ActionKind.values());
        addCounters(model);
        return "admin/report";
    }

    @GetMapping("/users/{id}")
    public String user(@PathVariable UUID id, Model model) {
        model.addAttribute("card", admin.userCard(id));
        model.addAttribute("actions", ActionKind.values());
        addCounters(model);
        return "admin/user";
    }

    @PostMapping("/reports/{id}/act")
    public String act(
            @PathVariable UUID id,
            @RequestParam ActionKind action,
            @RequestParam(required = false) String note,
            @RequestParam(required = false) Integer days,
            Principal principal) {
        admin.act(admin.adminId(principal.getName()), id, null, action, note, days);
        return "redirect:/admin/reports/" + id;
    }

    @PostMapping("/users/{id}/act")
    public String actOnUser(
            @PathVariable UUID id,
            @RequestParam ActionKind action,
            @RequestParam(required = false) String note,
            @RequestParam(required = false) Integer days,
            Principal principal) {
        admin.act(admin.adminId(principal.getName()), null, id, action, note, days);
        return "redirect:/admin/users/" + id;
    }

    @GetMapping("/errors")
    public String errors(Model model) {
        model.addAttribute("errors", telemetry.recentErrors());
        addCounters(model);
        return "admin/errors";
    }

    @GetMapping("/crashes")
    public String crashes(Model model) {
        model.addAttribute("groups", telemetry.crashGroups());
        addCounters(model);
        return "admin/crashes";
    }

    /**
     * The codes waiting for an answer. This is where the fallback delivery of
     * {@code CodeDelivery} is read from when no SMTP relay is configured: the panel is
     * locked to the owner anyway, and the codes expire on their own.
     */
    @GetMapping("/codes")
    public String codes(Model model) {
        List<VerificationCode> live = codes.findByExpiresAtAfter(Instant.now());
        Map<UUID, String> names = new HashMap<>();
        users.findAllById(live.stream().map(VerificationCode::getUserId).toList())
                .forEach(user -> names.put(user.getId(), user.getNickname()));
        model.addAttribute("codes", live.stream()
                .map(code -> new CodeRow(
                        names.getOrDefault(code.getUserId(), "—"),
                        code.getPurpose().name(),
                        code.getEmail() == null ? "—" : code.getEmail(),
                        code.getCode(),
                        code.getAttempts(),
                        code.getExpiresAt()))
                .toList());
        addCounters(model);
        return "admin/codes";
    }

    private void addCounters(Model model) {
        Instant dayAgo = Instant.now().minus(Duration.ofDays(1));
        model.addAttribute("openReports", admin.openReports());
        model.addAttribute("errorsToday", telemetry.serverErrorsSince(dayAgo));
        model.addAttribute("crashesToday", telemetry.crashesSince(dayAgo));
        model.addAttribute("codesLive", codes.countByExpiresAtAfter(Instant.now()));
    }

    /** Board coordinates the way the players see them: column letter and row number. */
    private static List<String> labels(List<MoveEntity> moves) {
        return moves.stream()
                .map(move -> "" + (char) ('A' + move.getX()) + (15 - move.getY()))
                .toList();
    }
}