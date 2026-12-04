package com.oldmermaidman.gomoku.backend.telemetry;

import com.oldmermaidman.gomoku.backend.testsupport.ApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /actuator/health} with SMTP unset (0.23.0).
 *
 * <p>The relay is optional by design — without it the codes go to the log and
 * {@code /admin/codes} — but Spring used to build a {@code MailSender} anyway (the
 * property exists and is empty) and its health indicator failed with "no password
 * specified?", so health answered {@code DOWN} and the Docker healthcheck, which greps
 * for {@code "status":"UP"}, kept the container unhealthy. The mail indicator is off,
 * and this test keeps it that way.
 */
@TestPropertySource(properties = {
        "spring.mail.host=",
        "spring.mail.port=587"
})
class HealthApiTest extends ApiTestSupport {

    @Test
    void healthIsUpWithoutAnSmtpRelay() throws Exception {
        Response health = get("/actuator/health", null);

        assertThat(health.status()).isEqualTo(200);
        assertThat(health.text("$.status")).isEqualTo("UP");
    }
}