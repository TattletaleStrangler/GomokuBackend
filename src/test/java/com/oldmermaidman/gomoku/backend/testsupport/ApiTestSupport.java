package com.oldmermaidman.gomoku.backend.testsupport;

import com.jayway.jsonpath.JsonPath;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Base for API tests: the application on a random port against a real PostgreSQL,
 * plus a tiny HTTP client.
 *
 * <p>Requests go through the real filter chain and JSON mapping, so these tests see
 * exactly what the Android client will see. Subclasses add {@code @TestPropertySource}
 * when they need different limits; that also gives them their own context.
 *
 * <p>The database container is started <b>once for the whole JVM</b> and deliberately
 * not managed by the Testcontainers extension: that extension stops a container after
 * the class that declared it, while Spring keeps a context (and its connection pool)
 * cached for later classes — which would leave them pointing at a dead port. Ryuk
 * removes the container when the JVM exits.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class ApiTestSupport {

    public static final String TEST_SECRET = "integration-test-secret-0123456789abcdef";

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

    static {
        if (!DockerClientFactory.instance().isDockerAvailable()) {
            throw new IllegalStateException(
                    "API tests need a running Docker engine: PostgreSQL runs in a Testcontainers container.");
        }
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("app.jwt.secret", () -> TEST_SECRET);
        // A line per call would bury the test output; the server keeps it on.
        registry.add("app.log.requests", () -> "false");
    }

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newHttpClient();

    /** The random port of this test's server, for socket clients. */
    protected int port() {
        return port;
    }

    /** A response body read through JsonPath: status plus the fields that matter. */
    public record Response(int status, String body, java.net.http.HttpHeaders headers) {

        public String header(String name) {
            return headers.firstValue(name).orElse(null);
        }

        public String text(String path) {
            return JsonPath.read(body, path);
        }

        public int number(String path) {
            return ((Number) JsonPath.read(body, path)).intValue();
        }

        public boolean has(String path) {
            try {
                return JsonPath.read(body, path) != null;
            } catch (RuntimeException e) {
                return false;
            }
        }

        /** A JSON boolean; false when the field is missing. */
        public boolean flag(String path) {
            try {
                return Boolean.TRUE.equals(JsonPath.read(body, path));
            } catch (RuntimeException e) {
                return false;
            }
        }

        /** How many elements a JSONPath filter matches; zero when nothing does. */
        public int size(String path) {
            return ((List<?>) JsonPath.read(body, path)).size();
        }

        /** The integers a JSONPath filter matches, in order. */
        public List<Integer> numbers(String path) {
            return ((List<?>) JsonPath.read(body, path)).stream()
                    .map(value -> ((Number) value).intValue())
                    .toList();
        }
    }

    /** Nicknames are unique, so every test uses its own. */
    protected static String nickname() {
        return "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    protected static String credentials(String nickname, String password) {
        return "{\"nickname\":\"" + nickname + "\",\"password\":\"" + password + "\"}";
    }

    protected static String refreshBody(String refreshToken) {
        return "{\"refreshToken\":\"" + refreshToken + "\"}";
    }

    protected Response register(String nickname, String password) throws Exception {
        return post("/api/v1/auth/register", credentials(nickname, password), null);
    }

    protected Response post(String path, String json, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return send(builder.build());
    }

    protected Response post(String path, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).POST(HttpRequest.BodyPublishers.noBody());
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return send(builder.build());
    }

    /**
     * A form POST, the way a browser submits the admin login page. Without a CSRF token
     * the security chain answers 403 — enough for tests that only check the limiter in
     * front of it.
     */
    protected Response postForm(String path, String body, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return send(builder.build());
    }

    protected Response get(String path, String token) throws Exception {
        return get(path, token, Map.of());
    }

    /** A GET with extra headers, for the rules that look at them (the admin access lock). */
    protected Response get(String path, String token, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).GET();
        headers.forEach(builder::header);
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return send(builder.build());
    }

    protected Response delete(String path, String json, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .method("DELETE", HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return send(builder.build());
    }

    private Response send(HttpRequest request) throws Exception {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Response(response.statusCode(), response.body(), response.headers());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }
}