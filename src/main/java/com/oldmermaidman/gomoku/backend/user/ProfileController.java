package com.oldmermaidman.gomoku.backend.user;

import com.oldmermaidman.gomoku.backend.auth.AuthService;
import com.oldmermaidman.gomoku.backend.auth.AuthenticatedUser;
import com.oldmermaidman.gomoku.backend.auth.dto.ConfirmCodeRequest;
import com.oldmermaidman.gomoku.backend.auth.dto.EmailRequest;
import com.oldmermaidman.gomoku.backend.auth.dto.ProfileResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The signed-in player's profile and record, plus the email address of the password
 * reset (FEATURES.md, B2).
 *
 * <p>Both email calls return the profile: the client shows what the server now thinks —
 * confirmed address, or the one still waiting for its code — without a second request.
 */
@RestController
@RequestMapping("/api/v1")
public class ProfileController {

    private final AuthService auth;

    public ProfileController(AuthService auth) {
        this.auth = auth;
    }

    @GetMapping("/me")
    public ProfileResponse me(@AuthenticationPrincipal AuthenticatedUser user) {
        return auth.profile(user.id());
    }

    /** Starts saving an address: a code is sent to it, nothing is stored yet. */
    @PostMapping("/me/email")
    public ProfileResponse saveEmail(
            @AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody EmailRequest request) {
        return auth.requestEmailChange(user.id(), request);
    }

    /** The code from the address makes it the confirmed one. */
    @PostMapping("/me/email/confirm")
    public ProfileResponse confirmEmail(
            @AuthenticationPrincipal AuthenticatedUser user,
            @Valid @RequestBody ConfirmCodeRequest request) {
        return auth.confirmEmail(user.id(), request);
    }
}