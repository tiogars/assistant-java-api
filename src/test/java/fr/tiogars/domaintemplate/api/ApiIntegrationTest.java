package fr.tiogars.domaintemplate.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.postgresql.PostgreSQLContainer;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.domains.auth.services.LoginAttemptLimiter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Base of the per-resource API integration tests: one shared PostgreSQL container and Spring context,
 * real HTTP through the security chain (session cookie, CSRF, Idempotency-Key). Background workers are
 * disabled so that tests drive them explicitly and deterministically.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.admin.username=assistant-test", "app.admin.password=assistant-test-password",
        "app.security.secure-cookie=false", "spring.jpa.hibernate.ddl-auto=update",
        "spring.session.jdbc.initialize-schema=never", "app.workers.enabled=false"
})
@Tag("Layer1")
public abstract class ApiIntegrationTest {
    protected static final String USERNAME = "assistant-test";
    protected static final String PASSWORD = "assistant-test-password";
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    static {
        POSTGRES.start();
    }

    @LocalServerPort
    protected int port;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected ObjectMapper mapper;

    @Autowired
    protected Access access;

    @Autowired
    private LoginAttemptLimiter limiter;

    protected HttpClient client;
    protected String csrf;

    /** Parsed HTTP answer. */
    public record Response(int status, HttpResponse<String> raw, JsonNode json) {
        public String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }

        public String code() {
            return json == null ? null : json.path("code").asString(null);
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            var tables = connection.getMetaData().getTables(null, "public", "spring_session", null);
            if (!tables.next()) {
                ScriptUtils.executeSqlScript(connection,
                        new ClassPathResource("org/springframework/session/jdbc/schema-postgresql.sql"));
            }
        }
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @BeforeEach
    void login() throws Exception {
        // Each case has its own login budget without weakening the production limiter.
        synchronized (limiter) {
            ((Map<?, ?>) ReflectionTestUtils.getField(limiter, "addresses")).clear();
        }
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        csrf = null;
        csrf = call("GET", "/api/v1/auth/csrf", null).json().get("csrf_token").asString();
        Response login = call("POST", "/api/v1/auth/login",
                "{\"username\":\"" + USERNAME + "\",\"password\":\"" + PASSWORD + "\"}");
        assertEquals(200, login.status(), login.raw().body());
        csrf = login.json().get("csrf_token").asString();
    }

    @AfterEach
    void closeClient() {
        if (client != null) {
            client.close();
        }
    }

    /** Account id of the configured test user (provisioned on first use). */
    protected UUID accountId() {
        return access.account(USERNAME).accountId();
    }

    /** A brand new company workspace owned by the test account (isolates each test's data). */
    protected UUID freshWorkspace() {
        return access.createWorkspace(accountId(), "company", "Test " + UUID.randomUUID());
    }

    protected UUID defaultProject(UUID workspaceId) {
        return jdbc.queryForObject("SELECT default_project_id FROM workspace WHERE id = ?", UUID.class, workspaceId);
    }

    /** Grants everything the AI gate needs, for tests that exercise AI preconditions. */
    protected void allowAi(UUID workspaceId, String policyVersion) {
        jdbc.update("UPDATE workspace SET ai_allowed = true WHERE id = ?", workspaceId);
        jdbc.update("UPDATE account SET ai_enabled = true WHERE id = ?", accountId());
        jdbc.update("INSERT INTO consent (id, workspace_id, account_id, purpose, policy_version, granted) "
                + "VALUES (?, ?, ?, 'ai_processing', ?, true)", UUID.randomUUID(), workspaceId, accountId(),
                policyVersion);
    }

    protected Response call(String method, String path, String body) throws Exception {
        return call(method, path, body, null);
    }

    protected Response call(String method, String path, String body, String ifMatch) throws Exception {
        return call(method, path, body, ifMatch, "POST".equals(method) ? UUID.randomUUID().toString() : null);
    }

    protected Response call(String method, String path, String body, String ifMatch, String idempotencyKey)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url(path))).timeout(Duration.ofSeconds(30));
        if (csrf != null) {
            builder.header("X-CSRF-Token", csrf);
        }
        if (ifMatch != null) {
            builder.header("If-Match", ifMatch);
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        JsonNode json = contentType.contains("json") && !response.body().isEmpty()
                ? mapper.readTree(response.body()) : null;
        return new Response(response.statusCode(), response, json);
    }

    /** Raw exchange (binary uploads/downloads); the CSRF header is added automatically. */
    protected HttpResponse<byte[]> raw(HttpRequest.Builder builder) throws Exception {
        if (csrf != null) {
            builder.header("X-CSRF-Token", csrf);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    protected String url(String path) {
        return "http://localhost:" + port + path;
    }

    protected static String w(UUID workspaceId) {
        return "/api/v1/workspaces/" + workspaceId;
    }
}
