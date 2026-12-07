package fr.tiogars.domaintemplate.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.admin.username=jdbc-owner", "app.admin.password=jdbc-test-password",
        "app.jwt.secret=legacy-signing-key-not-used-by-session-authentication",
        "app.security.secure-cookie=false", "spring.jpa.hibernate.ddl-auto=update",
        "spring.session.jdbc.initialize-schema=always", "spring.session.timeout=12h"})
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SessionAuthenticationJdbcTest {

    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @LocalServerPort
    private int port;
    @Autowired
    private JdbcTemplate jdbc;

    private final ObjectMapper json = new ObjectMapper();
    private HttpClient client;
    private String csrf;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM SPRING_SESSION");
        client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        var bootstrap = get("/api/v1/auth/csrf");
        assertThat(bootstrap.statusCode()).isEqualTo(200);
        assertThat(bootstrap.headers().allValues("Set-Cookie").getFirst())
                .contains("SESSION=", "HttpOnly", "SameSite=Lax", "Path=/");
        csrf = json.readTree(bootstrap.body()).get("csrf_token").asText();
    }

    @Test
    void opaqueCookieLoadsPersistedSecurityContextAndLogoutDeletesIt() throws Exception {
        login();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT MAX_INACTIVE_INTERVAL FROM SPRING_SESSION", Integer.class))
                .isEqualTo(43200);
        assertThat(jdbc.queryForList("SELECT ATTRIBUTE_NAME FROM SPRING_SESSION_ATTRIBUTES", String.class))
                .contains("SPRING_SECURITY_CONTEXT", "account.credentialSnapshot", "account.loginTime",
                        "account.deviceLabel");
        var identity = get("/api/v1/me");
        assertThat(identity.statusCode()).isEqualTo(200);
        assertThat(json.readTree(identity.body()).get("username").asText()).isEqualTo("jdbc-owner");
        var logout = client.send(HttpRequest.newBuilder(uri("/api/v1/auth/logout"))
                .header("X-CSRF-TOKEN", csrf).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(logout.statusCode()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION", Integer.class)).isZero();
        assertThat(get("/api/v1/me").statusCode()).isEqualTo(401);
    }

    @Test
    void concurrentSessionListsDoNotWriteMissingDeviceAttributes() throws Exception {
        login();
        // Sessions created before device labels existed must remain readable without mutating a GET.
        jdbc.update("DELETE FROM SPRING_SESSION_ATTRIBUTES WHERE ATTRIBUTE_NAME = 'account.deviceLabel'");
        var first = client.sendAsync(HttpRequest.newBuilder(uri("/api/v1/me/sessions")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        var second = client.sendAsync(HttpRequest.newBuilder(uri("/api/v1/me/sessions")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(first.join().statusCode()).isEqualTo(200);
        assertThat(second.join().statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION_ATTRIBUTES "
                + "WHERE ATTRIBUTE_NAME = 'account.deviceLabel'", Integer.class)).isZero();
    }

    @Test
    void persistedIdleExpirationDeniesThePreviouslyValidCookie() throws Exception {
        login();
        assertThat(get("/api/v1/me").statusCode()).isEqualTo(200);
        long expired = System.currentTimeMillis() - Duration.ofHours(13).toMillis();
        jdbc.update("UPDATE SPRING_SESSION SET LAST_ACCESS_TIME = ?, EXPIRY_TIME = ?", expired, expired);
        assertThat(get("/api/v1/me").statusCode()).isEqualTo(401);
    }

    @Test
    void generatedOpenApiDescribesCookieAndCsrfWithoutUndefinedSecuritySchemes() throws Exception {
        login();
        var response = get("/v3/api-docs");
        assertThat(response.statusCode()).isEqualTo(200);
        var document = json.readTree(response.body());
        assertThat(document.path("info").path("title").asText()).isEqualTo("Assistant API");
        var schemes = document.path("components").path("securitySchemes");
        assertThat(schemes.has("bearerAuth")).isFalse();
        assertThat(schemes.path("sessionCookie").path("in").asText()).isEqualTo("cookie");
        assertThat(schemes.path("sessionCookie").path("name").asText()).isEqualTo("SESSION");
        assertThat(schemes.path("csrfToken").path("in").asText()).isEqualTo("header");
        assertThat(schemes.path("csrfToken").path("name").asText()).isEqualTo("X-CSRF-TOKEN");
        var paths = document.path("paths");
        assertThat(paths.path("/api/v1/auth/csrf").path("get").path("security").isEmpty()).isTrue();
        assertThat(paths.path("/api/v1/me").path("get").path("security").get(0).has("sessionCookie")).isTrue();
        assertThat(paths.path("/api/v1/auth/logout").path("post").path("responses").has("204")).isTrue();
        for (var path : paths.properties()) {
            for (var operation : path.getValue().properties()) {
                if (!java.util.Set.of("get", "post", "put", "patch", "delete", "head", "options", "trace")
                        .contains(operation.getKey())) {
                    continue;
                }
                var security = operation.getValue().path("security");
                for (var requirement : security) {
                    for (var scheme : requirement.properties()) {
                        assertThat(schemes.has(scheme.getKey())).as("defined security scheme %s", scheme.getKey()).isTrue();
                    }
                }
                if (java.util.Set.of("post", "put", "patch", "delete").contains(operation.getKey())) {
                    assertThat(security.size()).isEqualTo(1);
                    assertThat(security.get(0).has("sessionCookie")).isTrue();
                    assertThat(security.get(0).has("csrfToken")).isTrue();
                }
            }
        }
    }

    private void login() throws Exception {
        var response = client.send(HttpRequest.newBuilder(uri("/api/v1/auth/login"))
                .header("Content-Type", "application/json").header("X-CSRF-TOKEN", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"username\":\"jdbc-owner\",\"password\":\"jdbc-test-password\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        csrf = json.readTree(response.body()).get("csrf_token").asText();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }
}
