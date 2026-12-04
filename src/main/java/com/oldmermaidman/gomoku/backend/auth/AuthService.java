package com.oldmermaidman.gomoku.backend.auth;

import com.oldmermaidman.gomoku.backend.auth.dto.ConfirmCodeRequest;
import com.oldmermaidman.gomoku.backend.auth.dto.CredentialsRequest;
import com.oldmermaidman.gomoku.backend.auth.dto.EmailRequest;
import com.oldmermaidman.gomoku.backend.auth.dto.PasswordChangeRequest;
import com.oldmermaidman.gomoku.backend.auth.dto.PasswordResetConfirmRequest;
import com.oldmermaidman.gomoku.backend.auth.dto.PasswordResetRequest;
import com.oldmermaidman.gomoku.backend.auth.dto.ProfileResponse;
import com.oldmermaidman.gomoku.backend.auth.dto.RefreshTokenRequest;
import com.oldmermaidman.gomoku.backend.auth.dto.StatsResponse;
import com.oldmermaidman.gomoku.backend.auth.dto.TokenResponse;
import com.oldmermaidman.gomoku.backend.auth.dto.UserResponse;
import com.oldmermaidman.gomoku.backend.common.ApiError;
import com.oldmermaidman.gomoku.backend.common.ApiException;
import com.oldmermaidman.gomoku.backend.moderation.BanRepository;
import com.oldmermaidman.gomoku.backend.common.RateLimiter;
import com.oldmermaidman.gomoku.backend.config.JwtProperties;
import com.oldmermaidman.gomoku.backend.config.RateLimitProperties;
import com.oldmermaidman.gomoku.backend.user.User;
import com.oldmermaidman.gomoku.backend.user.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/**
 * Registration, login and session handling.
 *
 * <p>Sessions are pairs of tokens: a short-lived access token (stateless JWT) and a
 * long-lived refresh token whose hash is stored here. Refreshing rotates the token —
 * the old one is revoked and linked to the new one — so a stolen token is usable at
 * most once, and a replayed one ends every session of that user.
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private static final int REFRESH_TOKEN_BYTES = 32;
    private static final String NICKNAME_TAKEN = "Nickname is already taken";
    private static final String BAD_CREDENTIALS = "Wrong nickname or password";

    /** Six digits, ten minutes, five wrong answers — for both code flows (V11). */
    private static final Duration CODE_TTL = Duration.ofMinutes(10);
    private static final int CODE_MAX_ATTEMPTS = 5;
    private static final int CODE_DIGITS = 6;

    private final UserRepository users;
    private final RefreshTokenRepository refreshTokens;
    private final VerificationCodeRepository codes;
    private final CodeDelivery delivery;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final JwtProperties jwtProperties;
    private final RateLimiter rateLimiter;
    private final RateLimitProperties rateLimitProperties;
    private final BanRepository bans;
    private final SecureRandom random = new SecureRandom();

    /**
     * Hash checked when the nickname is unknown, so an unknown account costs the same
     * time as a wrong password and does not reveal which nicknames exist.
     */
    private final String dummyHash;

    /**
     * A revocation that must survive the failure it reports. The theft response
     * below ends the whole token chain and then rejects the request — in one
     * transaction the rejection would roll the revocation back, so it runs in its own.
     */
    private final TransactionTemplate revocationTransaction;

    /**
     * Same trick for the wrong answers counted against a code: {@link #requireCode}
     * records the attempt and then rejects the request, and the rejection would roll
     * the record back — five wrong codes would otherwise cost nothing.
     */
    private final TransactionTemplate attemptTransaction;

    public AuthService(
            UserRepository users,
            RefreshTokenRepository refreshTokens,
            VerificationCodeRepository codes,
            CodeDelivery delivery,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            JwtProperties jwtProperties,
            RateLimiter rateLimiter,
            RateLimitProperties rateLimitProperties,
            BanRepository bans,
            PlatformTransactionManager transactionManager) {
        this.users = users;
        this.refreshTokens = refreshTokens;
        this.codes = codes;
        this.delivery = delivery;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.jwtProperties = jwtProperties;
        this.rateLimiter = rateLimiter;
        this.rateLimitProperties = rateLimitProperties;
        this.bans = bans;
        this.dummyHash = passwordEncoder.encode("gomoku-dummy-password");

        this.revocationTransaction = new TransactionTemplate(transactionManager);
        this.revocationTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.attemptTransaction = new TransactionTemplate(transactionManager);
        this.attemptTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional
    public TokenResponse register(CredentialsRequest request) {
        String nickname = request.nickname().trim();
        if (users.existsByNicknameIgnoreCase(nickname)) {
            throw new ApiException(ApiError.NICKNAME_TAKEN, NICKNAME_TAKEN);
        }

        User user = new User(
                UUID.randomUUID(),
                nickname,
                passwordEncoder.encode(request.password()),
                Instant.now());
        try {
            users.saveAndFlush(user);
        } catch (DataIntegrityViolationException e) {
            // Two registrations with the same nickname met at the unique index.
            throw new ApiException(ApiError.NICKNAME_TAKEN, NICKNAME_TAKEN);
        }
        return issueTokens(user);
    }

    @Transactional
    public TokenResponse login(CredentialsRequest request) {
        String nickname = request.nickname().trim();
        String guardKey = "login:" + nickname.toLowerCase(Locale.ROOT);

        // Guessing is stopped before any hashing: five wrong answers block the
        // nickname for a while (TZ_BACKEND.md §9).
        if (rateLimiter.isExceeded(
                guardKey, rateLimitProperties.maxFailedLogins(), rateLimitProperties.failedLoginWindow())) {
            throw new ApiException(ApiError.RATE_LIMITED, "Too many failed logins, try again later");
        }

        User user = users.findByNicknameIgnoreCase(nickname).orElse(null);

        // Same answer and about the same time for an unknown nickname, a deleted
        // account and a wrong password: the client must not learn which accounts exist.
        String hash = user == null ? dummyHash : user.getPasswordHash();
        boolean passwordMatches = passwordEncoder.matches(request.password(), hash);

        if (user == null || user.isDeleted() || !passwordMatches) {
            rateLimiter.tryAcquire(
                    guardKey, rateLimitProperties.maxFailedLogins(), rateLimitProperties.failedLoginWindow());
            throw new ApiException(ApiError.BAD_CREDENTIALS, BAD_CREDENTIALS);
        }

        rateLimiter.reset(guardKey);
        // A ban that closes the account is checked here; a ban from ranked play is not,
        // because such a player may still sign in and play rooms by code (B4).
        if (bans.isAccountBanned(user.getId(), Instant.now())) {
            throw new ApiException(ApiError.BANNED, "This account is closed by an administrator");
        }
        return issueTokens(user);
    }

    @Transactional
    public TokenResponse refresh(RefreshTokenRequest request) {
        RefreshToken stored = refreshTokens.findByTokenHash(hash(request.refreshToken()))
                .orElseThrow(() -> new ApiException(ApiError.TOKEN_INVALID, "Refresh token is not valid"));
        Instant now = Instant.now();

        if (stored.isRevoked()) {
            // A rotated token came back: it was replaced, so somebody is replaying a
            // chain they should not have — end every session. A token revoked without a
            // replacement (logout, password change, ban) is simply dead: presenting it
            // again is a 401, but it must not sign the other devices out.
            if (stored.getReplacedBy() != null) {
                revocationTransaction.executeWithoutResult(
                        status -> refreshTokens.revokeAllForUser(stored.getUserId(), now));
            }
            throw new ApiException(ApiError.TOKEN_INVALID, "Refresh token has already been used");
        }
        if (stored.isExpired(now)) {
            throw new ApiException(ApiError.TOKEN_EXPIRED, "Refresh token has expired");
        }

        User user = users.findByIdAndDeletedAtIsNull(stored.getUserId())
                .orElseThrow(() -> new ApiException(ApiError.TOKEN_INVALID, "Refresh token is not valid"));

        IssuedRefreshToken next = newRefreshToken(user.getId(), now);
        stored.revoke(next.entity().getId(), now);
        refreshTokens.save(next.entity());

        return new TokenResponse(
                jwtService.issueAccessToken(user.getId(), user.getNickname()),
                next.rawValue(),
                jwtService.accessTtlSeconds(),
                toResponse(user));
    }

    /** Idempotent: logging out of an unknown or already used token is not an error. */
    @Transactional
    public void logout(UUID userId, String rawRefreshToken) {
        refreshTokens.findByTokenHash(hash(rawRefreshToken))
                .filter(token -> token.getUserId().equals(userId) && !token.isRevoked())
                .ifPresent(token -> token.revoke(null, Instant.now()));
    }

    @Transactional
    public void deleteAccount(UUID userId, String password) {
        User user = users.findById(userId)
                .orElseThrow(() -> new ApiException(ApiError.UNAUTHORIZED, "Unknown account"));
        if (user.isDeleted()) {
            throw new ApiException(ApiError.ACCOUNT_DELETED, "Account is already deleted");
        }
        if (!passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new ApiException(ApiError.BAD_CREDENTIALS, "Wrong password");
        }

        user.anonymise(Instant.now());
        // Flush before the bulk update below: the bulk statement bypasses the entity
        // and must not leave the anonymisation pending in the persistence context.
        users.flush();
        refreshTokens.revokeAllForUser(userId, Instant.now());
    }

    // ---- email and password reset (V11) -----------------------------------

    /**
     * Starts saving an email address on the profile. The password proves the caller
     * owns the session; the code sent to the address proves they own the address too —
     * a stolen session alone must not be enough to redirect a password reset.
     *
     * <p>Nothing is stored yet: the address lands in {@code users.email} only when the
     * code sent to it is typed back, so a typo cannot silently break the recovery path.
     */
    @Transactional
    public ProfileResponse requestEmailChange(UUID userId, EmailRequest request) {
        User user = activeUser(userId);
        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new ApiException(ApiError.BAD_CREDENTIALS, "Wrong password");
        }

        String address = request.email().trim();
        if (users.existsByEmailIgnoreCase(address)) {
            throw new ApiException(ApiError.EMAIL_TAKEN, "This address is already in use");
        }
        VerificationCode code = issueCode(user, VerificationPurpose.EMAIL, address);
        delivery.send(address, user.getNickname(), "email confirmation", code.getCode());
        return profile(userId);
    }

    /** The pending address becomes the real one; the code is spent. */
    @Transactional
    public ProfileResponse confirmEmail(UUID userId, ConfirmCodeRequest request) {
        User user = activeUser(userId);
        VerificationCode waiting = requireCode(user, VerificationPurpose.EMAIL, request.code());

        user.setEmail(waiting.getEmail());
        users.save(user);
        codes.deleteByUserIdAndPurpose(userId, VerificationPurpose.EMAIL);
        log.info("email: {} confirmed for {}", waiting.getEmail(), user.getNickname());
        return profile(userId);
    }

    /**
     * Asks for a password reset code. It always answers the same way: an unknown
     * nickname, a deleted account and an address that does not match all send nothing
     * and look identical from outside, so the endpoint cannot be used to learn which
     * accounts exist or which address belongs to whom.
     */
    @Transactional
    public void requestPasswordReset(PasswordResetRequest request) {
        String nickname = request.nickname().trim();
        String address = request.email().trim();
        User user = users.findByNicknameIgnoreCase(nickname)
                .filter(found -> !found.isDeleted())
                .orElse(null);

        if (user == null || user.getEmail() == null || !user.getEmail().equals(address)) {
            log.info("password reset: no code sent for {}", nickname);
            return;
        }
        VerificationCode code = issueCode(user, VerificationPurpose.RESET, null);
        delivery.send(address, user.getNickname(), "password reset", code.getCode());
    }

    /**
     * Replaces the password with the code from the email. An unknown nickname, a wrong
     * code and an expired one are the same answer, so the open endpoint tells nothing
     * about the account. Every session of the account is revoked with the old password:
     * somebody who kept a token cannot come back in.
     */
    @Transactional
    public void confirmPasswordReset(PasswordResetConfirmRequest request) {
        User user = users.findByNicknameIgnoreCase(request.nickname().trim())
                .filter(found -> !found.isDeleted())
                .orElseThrow(() -> new ApiException(ApiError.CODE_INVALID, "The code is not valid"));
        requireCode(user, VerificationPurpose.RESET, request.code());

        user.setPasswordHash(passwordEncoder.encode(request.newPassword()));
        users.save(user);
        refreshTokens.revokeAllForUser(user.getId(), Instant.now());
        codes.deleteByUserIdAndPurpose(user.getId(), VerificationPurpose.RESET);
        log.info("password reset: {} replaced the password", user.getNickname());
    }

    /**
     * Codes nobody used are worthless once their window has passed. The rows are tiny,
     * but nothing reads them afterwards, so they are dropped hourly.
     */
    @Scheduled(initialDelay = 60_000, fixedDelay = 3_600_000)
    public void purgeExpiredCodes() {
        codes.deleteAll(codes.findByExpiresAtBefore(Instant.now()));
    }

    // ---- changing the password (0.22.0) -----------------------------------

    /**
     * Replaces the password of a signed-in account under its current password.
     *
     * <p>The current password is the proof: a stolen access token alone must not let
     * somebody change the password and lock the owner out. Every other session ends with
     * the change — whoever held a refresh token before it is signed out — while the
     * device that made the change keeps its own session alive (see
     * {@link #revokeOtherSessions}).
     */
    @Transactional
    public void changePassword(UUID userId, PasswordChangeRequest request) {
        User user = activeUser(userId);
        if (!passwordEncoder.matches(request.currentPassword(), user.getPasswordHash())) {
            throw new ApiException(ApiError.BAD_CREDENTIALS, "Wrong password");
        }

        user.setPasswordHash(passwordEncoder.encode(request.newPassword()));
        users.save(user);
        revokeOtherSessions(userId, request.refreshToken(), Instant.now());
        log.info("password: {} changed the password", user.getNickname());
    }

    /**
     * Ends every session of the account except the caller's own. The refresh token of the
     * changing device is kept, so the screen the password was changed on stays signed in;
     * an unknown token, a revoked one or one of another account keeps nothing and every
     * session ends (a call without a usable token is treated as "revoke everything").
     */
    private void revokeOtherSessions(UUID userId, String rawRefreshToken, Instant now) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            refreshTokens.revokeAllForUser(userId, now);
            return;
        }
        UUID keep = refreshTokens.findByTokenHash(hash(rawRefreshToken))
                .filter(token -> token.getUserId().equals(userId))
                .filter(token -> !token.isRevoked() && !token.isExpired(now))
                .map(RefreshToken::getId)
                .orElse(null);

        if (keep == null) {
            refreshTokens.revokeAllForUser(userId, now);
        } else {
            refreshTokens.revokeAllForUserExcept(userId, keep, now);
        }
    }

    /** Checks the typed code against the one waiting, counting the wrong answers. */
    private VerificationCode requireCode(User user, VerificationPurpose purpose, String typed) {
        VerificationCode stored = codes
                .findTopByUserIdAndPurposeOrderByCreatedAtDesc(user.getId(), purpose)
                .orElseThrow(() -> new ApiException(ApiError.CODE_INVALID, "The code is not valid"));

        Instant now = Instant.now();
        if (stored.isExpired(now) || stored.getAttempts() >= CODE_MAX_ATTEMPTS) {
            // Its own transaction: the rejection below would otherwise roll the
            // removal back and keep the dead code around.
            attemptTransaction.executeWithoutResult(status -> codes.delete(stored));
            throw new ApiException(ApiError.CODE_INVALID, "The code has expired");
        }
        if (!stored.getCode().equals(typed)) {
            stored.countAttempt();
            attemptTransaction.executeWithoutResult(status -> codes.saveAndFlush(stored));
            throw new ApiException(ApiError.CODE_INVALID, "The code is not valid");
        }
        return stored;
    }

    /** One code per purpose: a new one replaces the previous, so there is never a choice. */
    private VerificationCode issueCode(User user, VerificationPurpose purpose, String email) {
        Instant now = Instant.now();
        codes.deleteByUserIdAndPurpose(user.getId(), purpose);

        VerificationCode issued = new VerificationCode(
                user.getId(),
                purpose,
                String.format("%0" + CODE_DIGITS + "d", random.nextInt(1_000_000)),
                email,
                now.plus(CODE_TTL),
                now);
        try {
            codes.saveAndFlush(issued);
        } catch (DataIntegrityViolationException e) {
            // The address was taken between the check above and here (unique index in V11).
            throw new ApiException(ApiError.EMAIL_TAKEN, "This address is already in use");
        }
        return issued;
    }

    private User activeUser(UUID userId) {
        return users.findByIdAndDeletedAtIsNull(userId)
                .orElseThrow(() -> new ApiException(ApiError.UNAUTHORIZED, "Unknown account"));
    }

    @Transactional(readOnly = true)
    public ProfileResponse profile(UUID userId) {
        User user = activeUser(userId);
        UserRepository.StatsRow stats = users.statsFor(userId);
        // The address waiting for its code, so the profile screen can offer the code
        // field again after a restart (absent when nothing is pending).
        String pending = codes
                .findTopByUserIdAndPurposeAndExpiresAtAfter(
                        userId, VerificationPurpose.EMAIL, Instant.now())
                .map(VerificationCode::getEmail)
                .orElse(null);

        return new ProfileResponse(
                user.getId(),
                user.getNickname(),
                user.getRating(),
                user.getCreatedAt(),
                new StatsResponse(stats.getWins(), stats.getLosses(), stats.getDraws()),
                user.getEmail(),
                pending);
    }

    // ---- tokens -----------------------------------------------------------

    private TokenResponse issueTokens(User user) {
        Instant now = Instant.now();
        IssuedRefreshToken refresh = newRefreshToken(user.getId(), now);
        refreshTokens.save(refresh.entity());

        return new TokenResponse(
                jwtService.issueAccessToken(user.getId(), user.getNickname()),
                refresh.rawValue(),
                jwtService.accessTtlSeconds(),
                toResponse(user));
    }

    private static UserResponse toResponse(User user) {
        return new UserResponse(user.getId(), user.getNickname(), user.getCreatedAt());
    }

    /** A refresh token as stored, plus the value handed to the client exactly once. */
    private record IssuedRefreshToken(RefreshToken entity, String rawValue) {
    }

    private IssuedRefreshToken newRefreshToken(UUID userId, Instant now) {
        byte[] bytes = new byte[REFRESH_TOKEN_BYTES];
        random.nextBytes(bytes);
        String rawValue = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);

        RefreshToken entity = new RefreshToken(
                UUID.randomUUID(),
                userId,
                hash(rawValue),
                now,
                now.plus(jwtProperties.refreshTtl()));
        return new IssuedRefreshToken(entity, rawValue);
    }

    /** Only the hash is stored; the database never holds a usable token. */
    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JVM", e);
        }
    }
}