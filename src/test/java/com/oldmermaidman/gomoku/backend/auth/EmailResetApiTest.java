package com.oldmermaidman.gomoku.backend.auth;

import com.oldmermaidman.gomoku.backend.testsupport.ApiTestSupport;
import com.oldmermaidman.gomoku.backend.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The two code flows behind an email on the profile (V11): confirming a saved address
 * and replacing a forgotten password.
 *
 * <p>The rules worth pinning: the address is stored only after its code is typed, one
 * address belongs to one account, the open reset endpoint answers alike for a stranger
 * and for a wrong code (so no account can be probed through it), a successful reset ends
 * the sessions of the old password, and the codes die on their own — by time or by five
 * wrong answers.
 *
 * <p>No SMTP relay in the tests: the code goes out through the fallback of
 * {@code CodeDelivery} (the server log), and the tests read it the way the admin panel
 * does — from the table. Addresses are per test, because the unique index of V11 means
 * one address can only ever belong to one of them.
 */
@TestPropertySource(properties = {
        "app.rate-limit.per-ip=1000",
        "app.rate-limit.max-failed-logins=1000"
})
class EmailResetApiTest extends ApiTestSupport {

    private static final String MY_PASSWORD = "password-123";
    private static final String NEW_PASSWORD = "new-password-456";

    @Autowired
    private VerificationCodeRepository codes;

    @Autowired
    private UserRepository users;

    // ---- saving an address on the profile ---------------------------------

    @Test
    void savingAnAddressNeedsTheCurrentPassword() throws Exception {
        String nickname = nickname();
        String token = registerAndToken(nickname);

        Response refused = saveEmail(token, emailOf(nickname), "not-my-password");

        assertThat(refused.status()).isEqualTo(401);
        assertThat(refused.text("$.code")).isEqualTo("BAD_CREDENTIALS");
        assertThat(profile(token).has("$.email")).isFalse();
        assertThat(profile(token).has("$.pendingEmail")).isFalse();
    }

    @Test
    void theAddressOnlyLandsInTheProfileAfterItsCode() throws Exception {
        String nickname = nickname();
        String token = registerAndToken(nickname);
        String address = emailOf(nickname);

        Response started = saveEmail(token, address, MY_PASSWORD);
        assertThat(started.status()).isEqualTo(200);
        assertThat(started.text("$.pendingEmail")).isEqualTo(address);
        assertThat(started.has("$.email")).isFalse();

        UUID userId = idOf(started);
        String code = latestCode(userId, VerificationPurpose.EMAIL);
        assertThat(code).matches("\\d{6}");

        // A wrong answer costs one of the five attempts and changes nothing.
        Response wrong = confirmEmail(token, otherCode(code));
        assertThat(wrong.status()).isEqualTo(400);
        assertThat(wrong.text("$.code")).isEqualTo("CODE_INVALID");
        assertThat(profile(token).has("$.email")).isFalse();
        assertThat(profile(token).text("$.pendingEmail")).isEqualTo(address);

        Response confirmed = confirmEmail(token, code);
        assertThat(confirmed.status()).isEqualTo(200);
        assertThat(confirmed.text("$.email")).isEqualTo(address);
        assertThat(confirmed.has("$.pendingEmail")).isFalse();
        assertThat(latestCode(userId, VerificationPurpose.EMAIL)).isNull();
        // And the profile keeps it after a reload.
        assertThat(profile(token).text("$.email")).isEqualTo(address);
    }

    @Test
    void anAddressBelongsToOneAccountOnly() throws Exception {
        String first = registerAndToken(nickname());
        String second = registerAndToken(nickname());
        String address = emailOf(nickname());
        saveAndConfirm(first, address);

        Response refused = saveEmail(second, address, MY_PASSWORD);

        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.text("$.code")).isEqualTo("EMAIL_TAKEN");
    }

    @Test
    void fiveWrongCodesKillTheCode() throws Exception {
        String nickname = nickname();
        String token = registerAndToken(nickname);
        Response started = saveEmail(token, emailOf(nickname), MY_PASSWORD);
        assertThat(started.status()).isEqualTo(200);
        String code = latestCode(idOf(started), VerificationPurpose.EMAIL);
        assertThat(code).matches("\\d{6}");

        for (int i = 0; i < 5; i++) {
            assertThat(confirmEmail(token, otherCode(code)).status()).isEqualTo(400);
        }

        // Spent: even the right answer no longer works, a new code has to be asked for.
        assertThat(confirmEmail(token, code).status()).isEqualTo(400);
        assertThat(profile(token).has("$.email")).isFalse();
    }

    @Test
    void deletingTheAccountErasesTheAddress() throws Exception {
        String nickname = nickname();
        String token = registerAndToken(nickname);
        saveAndConfirm(token, emailOf(nickname));
        UUID userId = userId(token);

        Response deleted = delete("/api/v1/auth/account", "{\"password\":\"" + MY_PASSWORD + "\"}", token);

        assertThat(deleted.status()).isEqualTo(204);
        assertThat(users.findById(userId)).hasValueSatisfying(
                user -> assertThat(user.getEmail()).isNull());
    }

    // ---- resetting a forgotten password -----------------------------------

    @Test
    void aResetCodeGoesOutOnlyWhenTheNicknameAndTheAddressMatch() throws Exception {
        String nickname = nickname();
        String token = registerAndToken(nickname);
        String address = emailOf(nickname);
        saveAndConfirm(token, address);
        UUID userId = userId(token);

        // A stranger's nickname: 204, nothing issued.
        assertThat(requestReset(nickname + "x", address).status()).isEqualTo(204);
        assertThat(codes.findTopByUserIdAndPurposeOrderByCreatedAtDesc(userId, VerificationPurpose.RESET))
                .isEmpty();

        // The right nickname with somebody else's address: the same.
        assertThat(requestReset(nickname, emailOf(nickname + "y")).status()).isEqualTo(204);
        assertThat(codes.findTopByUserIdAndPurposeOrderByCreatedAtDesc(userId, VerificationPurpose.RESET))
                .isEmpty();

        // The pair on file: 204 and a code.
        assertThat(requestReset(nickname, address).status()).isEqualTo(204);
        assertThat(latestCode(userId, VerificationPurpose.RESET)).matches("\\d{6}");
    }

    @Test
    void resetReplacesThePasswordAndEndsEverySession() throws Exception {
        String nickname = nickname();
        Response registered = register(nickname, MY_PASSWORD);
        String refreshToken = registered.text("$.refreshToken");
        String token = registered.text("$.accessToken");
        String address = emailOf(nickname);
        saveAndConfirm(token, address);
        UUID userId = userId(token);

        assertThat(requestReset(nickname, address).status()).isEqualTo(204);
        String code = latestCode(userId, VerificationPurpose.RESET);

        Response confirmed = confirmReset(nickname, code, NEW_PASSWORD);
        assertThat(confirmed.status()).isEqualTo(204);
        assertThat(latestCode(userId, VerificationPurpose.RESET)).isNull();

        // The old password is gone, the new one opens the door, the old sessions with it.
        assertThat(login(nickname, MY_PASSWORD).status()).isEqualTo(401);
        assertThat(login(nickname, MY_PASSWORD).text("$.code")).isEqualTo("BAD_CREDENTIALS");
        assertThat(login(nickname, NEW_PASSWORD).status()).isEqualTo(200);

        Response replayed = post("/api/v1/auth/refresh", refreshBody(refreshToken), null);
        assertThat(replayed.status()).isEqualTo(401);
        assertThat(replayed.text("$.code")).isEqualTo("TOKEN_INVALID");
    }

    @Test
    void theOpenResetEndpointAnswersStrangersAndMistakesAlike() throws Exception {
        String nickname = nickname();
        String token = registerAndToken(nickname);
        String address = emailOf(nickname);
        saveAndConfirm(token, address);
        UUID userId = userId(token);
        assertThat(requestReset(nickname, address).status()).isEqualTo(204);
        String code = latestCode(userId, VerificationPurpose.RESET);

        Response wrongCode = confirmReset(nickname, otherCode(code), NEW_PASSWORD);
        assertThat(wrongCode.status()).isEqualTo(400);
        assertThat(wrongCode.text("$.code")).isEqualTo("CODE_INVALID");

        // An unknown nickname is the same answer as a wrong code: nothing to probe.
        Response unknown = confirmReset(nickname + "z", "123456", NEW_PASSWORD);
        assertThat(unknown.status()).isEqualTo(400);
        assertThat(unknown.text("$.code")).isEqualTo("CODE_INVALID");
    }

    // ---- helpers ----------------------------------------------------------

    /** Addresses are unique across accounts, so every test brings its own. */
    private static String emailOf(String nickname) {
        return nickname + "@example.com";
    }

    private String registerAndToken(String nickname) throws Exception {
        Response registered = register(nickname, MY_PASSWORD);
        assertThat(registered.status()).isEqualTo(201);
        return registered.text("$.accessToken");
    }

    private Response profile(String token) throws Exception {
        return get("/api/v1/me", token);
    }

    private UUID userId(String token) throws Exception {
        return UUID.fromString(profile(token).text("$.id"));
    }

    private static UUID idOf(Response profile) {
        return UUID.fromString(profile.text("$.id"));
    }

    private Response saveEmail(String token, String email, String password) throws Exception {
        return post("/api/v1/me/email",
                "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}", token);
    }

    private Response confirmEmail(String token, String code) throws Exception {
        return post("/api/v1/me/email/confirm", "{\"code\":\"" + code + "\"}", token);
    }

    private Response requestReset(String nickname, String email) throws Exception {
        return post("/api/v1/auth/password-reset/request",
                "{\"nickname\":\"" + nickname + "\",\"email\":\"" + email + "\"}", null);
    }

    private Response confirmReset(String nickname, String code, String password) throws Exception {
        return post("/api/v1/auth/password-reset/confirm",
                "{\"nickname\":\"" + nickname + "\",\"code\":\"" + code
                        + "\",\"newPassword\":\"" + password + "\"}", null);
    }

    private Response login(String nickname, String password) throws Exception {
        return post("/api/v1/auth/login", credentials(nickname, password), null);
    }

    /** The code the server issued, read the way the admin panel reads it. */
    private String latestCode(UUID userId, VerificationPurpose purpose) {
        return codes.findTopByUserIdAndPurposeOrderByCreatedAtDesc(userId, purpose)
                .map(VerificationCode::getCode)
                .orElse(null);
    }

    /** The same shape as a code, but never the one that was issued. */
    private static String otherCode(String issued) {
        return String.format("%06d", (Integer.parseInt(issued) + 1) % 1_000_000);
    }

    private void saveAndConfirm(String token, String email) throws Exception {
        Response started = saveEmail(token, email, MY_PASSWORD);
        assertThat(started.status()).isEqualTo(200);
        String code = latestCode(idOf(started), VerificationPurpose.EMAIL);
        assertThat(confirmEmail(token, code).status()).isEqualTo(200);
    }
}