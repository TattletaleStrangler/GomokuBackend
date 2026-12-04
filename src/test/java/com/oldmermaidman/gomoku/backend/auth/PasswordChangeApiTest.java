package com.oldmermaidman.gomoku.backend.auth;

import com.oldmermaidman.gomoku.backend.testsupport.ApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Changing the password under the current one (0.22.0).
 *
 * <p>The rules worth pinning: the current password is the proof (an access token alone is
 * not enough), the new password has the same borders as a registration one, every other
 * session ends with the change — and the device that made it stays signed in, so the
 * player is not thrown out of the screen they were using.
 */
@TestPropertySource(properties = {
        "app.rate-limit.per-ip=1000",
        "app.rate-limit.max-failed-logins=1000"
})
class PasswordChangeApiTest extends ApiTestSupport {

    private static final String OLD_PASSWORD = "password-123";
    private static final String NEW_PASSWORD = "new-password-456";

    @Test
    void theNewPasswordReplacesTheOldOne() throws Exception {
        String nickname = nickname();
        Response registered = register(nickname, OLD_PASSWORD);
        assertThat(registered.status()).isEqualTo(201);

        Response changed = change(
                registered.text("$.accessToken"),
                OLD_PASSWORD,
                NEW_PASSWORD,
                registered.text("$.refreshToken"));

        assertThat(changed.status()).isEqualTo(204);
        assertThat(login(nickname, OLD_PASSWORD).status()).isEqualTo(401);
        assertThat(login(nickname, OLD_PASSWORD).text("$.code")).isEqualTo("BAD_CREDENTIALS");
        assertThat(login(nickname, NEW_PASSWORD).status()).isEqualTo(200);
    }

    @Test
    void theCurrentPasswordIsTheProof() throws Exception {
        String nickname = nickname();
        String token = registerAndToken(nickname);

        Response refused = change(token, "not-my-password", NEW_PASSWORD, null);

        assertThat(refused.status()).isEqualTo(401);
        assertThat(refused.text("$.code")).isEqualTo("BAD_CREDENTIALS");
        // Nothing changed: the old password still opens the account.
        assertThat(login(nickname, OLD_PASSWORD).status()).isEqualTo(200);
    }

    @Test
    void everyOtherSessionEndsAndTheCallerKeepsTheirs() throws Exception {
        String nickname = nickname();
        Response first = register(nickname, OLD_PASSWORD);
        String myToken = first.text("$.accessToken");
        String myRefresh = first.text("$.refreshToken");

        // A second device signs in with the same password.
        String otherRefresh = login(nickname, OLD_PASSWORD).text("$.refreshToken");

        assertThat(change(myToken, OLD_PASSWORD, NEW_PASSWORD, myRefresh).status()).isEqualTo(204);

        // The other device is out: its refresh token was revoked with the change.
        Response rejected = post("/api/v1/auth/refresh", refreshBody(otherRefresh), null);
        assertThat(rejected.status()).isEqualTo(401);
        assertThat(rejected.text("$.code")).isEqualTo("TOKEN_INVALID");

        // The device that changed the password stays signed in.
        assertThat(post("/api/v1/auth/refresh", refreshBody(myRefresh), null).status()).isEqualTo(200);
    }

    @Test
    void withoutTheCallersRefreshTokenEverySessionEnds() throws Exception {
        String nickname = nickname();
        Response registered = register(nickname, OLD_PASSWORD);
        String refresh = registered.text("$.refreshToken");

        assertThat(change(registered.text("$.accessToken"), OLD_PASSWORD, NEW_PASSWORD, null).status())
                .isEqualTo(204);

        assertThat(post("/api/v1/auth/refresh", refreshBody(refresh), null).status()).isEqualTo(401);
    }

    @Test
    void theChangeNeedsASessionAndAValidNewPassword() throws Exception {
        String nickname = nickname();
        String token = registerAndToken(nickname);

        // No token at all: the endpoint is behind the session, like the rest of /me.
        Response anonymous = post(
                "/api/v1/me/password",
                "{\"currentPassword\":\"" + OLD_PASSWORD + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}",
                null);
        assertThat(anonymous.status()).isEqualTo(401);

        // The new password keeps the registration borders.
        Response tooShort = change(token, OLD_PASSWORD, "short", null);
        assertThat(tooShort.status()).isEqualTo(400);
        assertThat(tooShort.text("$.code")).isEqualTo("VALIDATION_FAILED");

        // And the rejected calls left the password untouched.
        assertThat(login(nickname, OLD_PASSWORD).status()).isEqualTo(200);
    }

    // ---- helpers ----------------------------------------------------------

    private String registerAndToken(String nickname) throws Exception {
        Response registered = register(nickname, OLD_PASSWORD);
        assertThat(registered.status()).isEqualTo(201);
        return registered.text("$.accessToken");
    }

    private Response change(String token, String current, String next, String refreshToken) throws Exception {
        String body = "{\"currentPassword\":\"" + current + "\",\"newPassword\":\"" + next + "\""
                + (refreshToken == null ? "" : ",\"refreshToken\":\"" + refreshToken + "\"")
                + "}";
        return post("/api/v1/me/password", body, token);
    }

    private Response login(String nickname, String password) throws Exception {
        return post("/api/v1/auth/login", credentials(nickname, password), null);
    }
}
