package com.oldmermaidman.gomoku.backend.auth;

import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

/**
 * Hands a code to the player — the hybrid delivery agreed with the owner.
 *
 * <p>With an SMTP relay configured ({@code SPRING_MAIL_*}) the code goes by email, like
 * a normal service would. Without it — locally, or until the owner fills in the
 * variables — nothing is sent anywhere: the code goes to the server log, and the admin
 * panel shows it on {@code /admin/codes}. A relay that is configured but failing falls
 * back to the log as well, so a mail problem never locks the player out of their own
 * account.
 *
 * <p>The text is English on purpose: the server sends codes, never prose the client
 * would have to translate (TZ_BACKEND.md §7).
 */
@Component
public class CodeDelivery {

    private static final Logger log = LoggerFactory.getLogger(CodeDelivery.class);

    private final ObjectProvider<JavaMailSender> mail;
    private final String host;
    private final String from;
    private final String username;

    public CodeDelivery(
            ObjectProvider<JavaMailSender> mail,
            @Value("${spring.mail.host:}") String host,
            @Value("${app.mail.from:}") String from,
            @Value("${spring.mail.username:}") String username) {
        this.mail = mail;
        this.host = host;
        this.from = from;
        this.username = username;
    }

    /**
     * Delivers {@code code} to {@code email}. Never throws: a delivery problem is the
     * server's, and the fallback (log / admin panel) keeps the flow usable.
     */
    public void send(String email, String nickname, String what, String code) {
        if (sendMail(email, nickname, what, code)) {
            return;
        }
        // The fallback the owner picked: the code is readable where the server's output
        // is (logs, /admin/codes) until an SMTP relay is configured.
        log.info("code: {} for {} ({}) is {} — no SMTP relay, copy it from here or /admin/codes",
                what, nickname, email == null ? "no address" : email, code);
    }

    /** @true when the relay accepted the message. */
    private boolean sendMail(String email, String nickname, String what, String code) {
        if (host.isBlank() || email == null || email.isBlank()) {
            return false;
        }
        JavaMailSender sender = mail.getIfAvailable();
        if (sender == null) {
            return false;
        }
        try {
            MimeMessage message = sender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true);
            helper.setFrom(from());
            helper.setTo(email);
            helper.setSubject("Gomoku — " + what);
            helper.setText(body(nickname, what, code));
            sender.send(message);
            log.info("code: {} for {} sent to {}", what, nickname, email);
            return true;
        } catch (Exception e) {
            // MessagingException from the helper, anything from the relay: either way
            // the fallback keeps the flow usable.
            log.warn("code: {} for {} could not be emailed ({}), falling back to the log",
                    what, nickname, e.toString());
            return false;
        }
    }

    private static String body(String nickname, String what, String code) {
        return "Hello " + nickname + ",\n\n"
                + "Your " + what + " code: " + code + "\n"
                + "It is valid for 10 minutes.\n\n"
                + "Gomoku";
    }

    /**
     * The address the letter comes from: the configured one, else the relay's own
     * account (most relays accept only that), else a placeholder for local runs.
     */
    private String from() {
        if (!from.isBlank()) {
            return from;
        }
        return username.isBlank() ? "no-reply@localhost" : username;
    }
}