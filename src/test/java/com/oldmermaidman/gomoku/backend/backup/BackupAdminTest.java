package com.oldmermaidman.gomoku.backend.backup;

import com.oldmermaidman.gomoku.backend.testsupport.GameTestSupport;
import com.oldmermaidman.gomoku.backend.user.User;
import com.oldmermaidman.gomoku.backend.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The backup page of the admin panel (FEATURES.md, «Бэкапы») through a real browser
 * session: the page lists what the backup container wrote, the download gives exactly
 * that file, and «Сделать сейчас» leaves a request the container picks up.
 */
class BackupAdminTest extends GameTestSupport {

    /** The store reads these instead of the Docker volumes; the context is built around them. */
    private static final Path BACKUPS = tempDirectory("gomoku-backups");
    private static final Path REQUESTS = tempDirectory("gomoku-requests");

    private static final String HTML_CSRF = "name=\"_csrf\"\\s+value=\"([^\"]+)\"";

    @DynamicPropertySource
    static void backupDirectories(DynamicPropertyRegistry registry) {
        registry.add("app.backup.directory", BACKUPS::toString);
        registry.add("app.backup.request-directory", REQUESTS::toString);
    }

    @Autowired
    private UserRepository users;

    /** A browser: keeps the session cookie, never follows redirects on its own. */
    private final HttpClient browser = HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @BeforeEach
    void emptyTheDirectories() throws IOException {
        deleteFiles(BACKUPS);
        deleteFiles(REQUESTS);
    }

    @Test
    void thePageListsDumpsAndTheLastStatus() throws Exception {
        Player admin = newPlayer();
        promote(admin);
        signIn(admin);

        Path dump = writeDump("gomoku-2026-12-05_030000.dump", 2048);
        Files.setLastModifiedTime(dump, FileTime.from(Instant.parse("2026-12-05T03:00:00Z")));
        writeStatus(BackupStore.BACKUP_STATUS_FILE, """
                result=ok
                at=2026-12-05T03:00:12Z
                file=gomoku-2026-12-05_030000.dump
                bytes=2048
                message=
                """);
        writeStatus(BackupStore.VERIFY_STATUS_FILE, """
                result=ok
                at=2026-12-05T04:00:00Z
                file=gomoku-2026-12-05_030000.dump
                message=
                detail=tables=11 users=3 games=12 moves=180
                """);

        HttpResponse<String> page = get("/admin/backups");

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body())
                .contains("Бэкапы")
                .contains("gomoku-2026-12-05_030000.dump")
                .contains("05.12.2026 03:00 UTC")
                .contains("2 КБ")
                // The verification says what it actually restored, not just "ok".
                .contains("tables=11 users=3 games=12 moves=180")
                .contains("/admin/backups/download/gomoku-2026-12-05_030000.dump");
    }

    @Test
    void aDumpIsDownloadedAndNothingElseIs() throws Exception {
        Player admin = newPlayer();
        promote(admin);
        signIn(admin);
        String content = "PGDMP fake dump for the download test";
        writeDump("gomoku-2026-12-05_030000.dump", content.getBytes(StandardCharsets.UTF_8));
        Files.writeString(BACKUPS.resolve("secret.txt"), "not a dump");

        HttpResponse<String> dump = get("/admin/backups/download/gomoku-2026-12-05_030000.dump");

        assertThat(dump.statusCode()).isEqualTo(200);
        assertThat(dump.body()).isEqualTo(content);
        assertThat(dump.headers().firstValue("Content-Disposition").orElse(""))
                .contains("attachment")
                .contains("gomoku-2026-12-05_030000.dump");

        assertThat(get("/admin/backups/download/secret.txt").statusCode()).isEqualTo(404);
        // The pattern is well formed, but there is no such file.
        assertThat(get("/admin/backups/download/gomoku-2099-01-01_000000.dump").statusCode())
                .isEqualTo(404);
        // Anything with a path separator cannot match the name pattern at all.
        assertThat(get("/admin/backups/download/..%2Fsecret.txt").statusCode()).isNotEqualTo(200);
    }

    @Test
    void theRunButtonLeavesARequestForTheContainer() throws Exception {
        Player admin = newPlayer();
        promote(admin);
        signIn(admin);
        String csrf = csrf(get("/admin/backups").body());

        HttpResponse<String> run = postForm("/admin/backups/run", "_csrf=" + encode(csrf));

        assertThat(run.statusCode()).isEqualTo(302);
        assertThat(run.headers().firstValue("Location").orElse(""))
                .isEqualTo("/admin/backups?requested=ok");
        try (Stream<Path> files = Files.list(REQUESTS)) {
            assertThat(files.map(path -> path.getFileName().toString()))
                    .isNotEmpty()
                    .allMatch(name -> name.startsWith("backup-") && name.endsWith(".request"));
        }
    }

    @Test
    void aFailedRunIsReportedAndThePageExplainsTheEmptyDirectory() throws Exception {
        Player admin = newPlayer();
        promote(admin);
        signIn(admin);

        HttpResponse<String> page = get("/admin/backups?requested=failed");

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body())
                .contains("Копий пока нет")
                .contains("Не удалось отправить запрос");
    }

    @Test
    void thePageIsClosedToPlayersAndToAnonymousVisitors() throws Exception {
        Player player = newPlayer();

        assertThat(get("/admin/backups").statusCode()).isNotEqualTo(200);
        assertThat(get("/admin/backups", player.token()).status()).isNotEqualTo(200);
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private void signIn(Player player) throws Exception {
        HttpResponse<String> loginPage = get("/admin/login");
        assertThat(loginPage.statusCode()).isEqualTo(200);
        String form = "username=" + encode(player.nickname())
                + "&password=" + encode("password-123")
                + "&_csrf=" + encode(csrf(loginPage.body()));
        HttpResponse<String> login = postForm("/admin/login", form);
        assertThat(login.statusCode()).as("form login").isEqualTo(302);
        assertThat(login.headers().firstValue("Location").orElse("")).contains("/admin/reports");
    }

    private void promote(Player player) {
        User user = users.findByNicknameIgnoreCase(player.nickname()).orElseThrow();
        user.promoteToAdmin();
        users.save(user);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return browser.send(
                HttpRequest.newBuilder(uri(path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> postForm(String path, String form) throws Exception {
        return browser.send(
                HttpRequest.newBuilder(uri(path))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port() + path);
    }

    private static String csrf(String html) {
        Matcher matcher = Pattern.compile(HTML_CSRF).matcher(html);
        assertThat(matcher.find()).as("a CSRF token on the page").isTrue();
        return matcher.group(1);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static Path writeDump(String name, int bytes) throws IOException {
        return writeDump(name, new byte[bytes]);
    }

    private static Path writeDump(String name, byte[] content) throws IOException {
        Path file = BACKUPS.resolve(name);
        Files.write(file, content);
        return file;
    }

    private static void writeStatus(String name, String content) throws IOException {
        Files.writeString(BACKUPS.resolve(name), content);
    }

    private static void deleteFiles(Path directory) throws IOException {
        Files.createDirectories(directory);
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.toList()) {
                Files.deleteIfExists(file);
            }
        }
    }

    private static Path tempDirectory(String prefix) {
        try {
            return Files.createTempDirectory(prefix);
        } catch (IOException cannotCreate) {
            throw new IllegalStateException(cannotCreate);
        }
    }
}
