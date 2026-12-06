package fr.tiogars.domaintemplate.domains.assistant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Real PostgreSQL and real HTTP/security filter chain, not an in-memory persistence substitute. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.admin.username=assistant-test", "app.admin.password=assistant-test-password",
        "app.security.secure-cookie=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.session.jdbc.initialize-schema=never", "spring.session.timeout=12h"
})
@Testcontainers
@Tag("Layer1")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AssistantStatePostgresTest {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    @LocalServerPort
    private int port;

    @Autowired
    private AssistantStateService service;

    @Autowired
    private AssistantStateRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transactions;

    @Autowired
    private ObjectMapper mapper;

    private HttpClient client;
    private String csrf;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            ScriptUtils.executeSqlScript(connection,
                    new ClassPathResource("org/springframework/session/jdbc/schema-postgresql.sql"));
        }
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @BeforeEach
    void initialize() throws Exception {
        jdbc.update("DELETE FROM assistant_state");
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        HttpResponse<String> anonymous = request("GET", "/api/v1/assistant/state", null, null);
        assertEquals(401, anonymous.statusCode());
        HttpResponse<String> token = request("GET", "/api/v1/auth/csrf", null, null);
        assertEquals(200, token.statusCode());
        csrf = mapper.readTree(token.body()).get("csrf_token").asString();
        HttpResponse<String> login = request("POST", "/api/v1/auth/login",
                "{\"username\":\"assistant-test\",\"password\":\"assistant-test-password\"}", null);
        assertEquals(200, login.statusCode(), login.body());
        csrf = mapper.readTree(login.body()).get("csrf_token").asString();
    }

    @AfterEach
    void closeClient() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    void fullHttpFlowPersistsProjectsNotesHistoryClassificationDiscussionsAndTasks() throws Exception {
        HttpResponse<String> first = request("GET", "/api/v1/assistant/state", null, null);
        assertEquals(200, first.statusCode(), first.body());
        assertEquals("\"0\"", first.headers().firstValue("ETag").orElseThrow());
        assertTrue(first.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
        assertEquals(AssistantState.initial(), response(first).state());
        AssistantState state = AssistantFixtures.rich();
        String payload = mapper.writeValueAsString(state);
        assertEquals(428, request("PUT", "/api/v1/assistant/state", payload, null).statusCode());
        HttpResponse<String> created = request("PUT", "/api/v1/assistant/state", payload, "\"0\"");
        assertEquals(200, created.statusCode(), created.body());
        assertEquals("\"1\"", created.headers().firstValue("ETag").orElseThrow());
        assertEquals(state, response(created).state());
        assertEquals(1, response(created).version());
        assertEquals("jsonb", jdbc.queryForObject(
                "SELECT pg_typeof(payload)::text FROM assistant_state", String.class));
        assertEquals(state, mapper.readValue(jdbc.queryForObject(
                "SELECT payload::text FROM assistant_state", String.class), AssistantState.class));

        // Fresh service transaction and HTTP request see committed data, not a local browser snapshot.
        assertEquals(state, service.read().state());
        assertEquals(state, response(request("GET", "/api/v1/assistant/state", null, null)).state());
        HttpResponse<String> stale = request("PUT", "/api/v1/assistant/state",
                mapper.writeValueAsString(AssistantState.initial()), "\"0\"");
        assertEquals(412, stale.statusCode(), stale.body());
        assertTrue(stale.headers().firstValue("Content-Type").orElseThrow().startsWith("application/problem+json"));
        assertEquals("VERSION_CONFLICT", mapper.readTree(stale.body()).get("code").asString());
        assertEquals(state, service.read().state());
        var second = AssistantFixtures.revision(2, "Second revision", "Saved again");
        AssistantState edited = AssistantFixtures.notes(state, List.of(AssistantFixtures.note(second,
                List.of(state.notes().getFirst().snapshot(), second), false)));
        HttpResponse<String> saved = request("PUT", "/api/v1/assistant/state",
                mapper.writeValueAsString(edited), "\"1\"");
        assertEquals(200, saved.statusCode(), saved.body());
        assertEquals(2, response(saved).version());
        assertEquals(2, service.read().state().notes().getFirst().revisions().size());

        var old = edited.discussions().getFirst();
        var sent = new AssistantState.Discussion(old.id(), old.workspace(), old.project(), old.title(), old.subject(),
                List.of(new AssistantState.Message(AssistantFixtures.MESSAGE, "Persisted user message", AssistantFixtures.NOW)));
        AssistantState messaged = new AssistantState(edited.profile(), edited.projects(), edited.notes(),
                edited.classifications(), List.of(sent), edited.tasks());
        assertEquals(200, request("PUT", "/api/v1/assistant/state",
                mapper.writeValueAsString(messaged), "\"2\"").statusCode());
        AssistantState archived = AssistantFixtures.archive(messaged, true, true);
        HttpResponse<String> archive = request("PUT", "/api/v1/assistant/state",
                mapper.writeValueAsString(archived), "\"3\"");
        assertEquals(200, archive.statusCode(), archive.body());
        assertEquals(archived, service.read().state());
        assertTrue(service.read().state().tasks().getFirst().paused());

        HttpResponse<String> noOp = request("PUT", "/api/v1/assistant/state",
                mapper.writeValueAsString(archived), "\"4\"");
        assertEquals(200, noOp.statusCode(), noOp.body());
        assertEquals("\"4\"", noOp.headers().firstValue("ETag").orElseThrow());
    }

    @Test
    void invalidLifecycleIs422Or409AndNeverPartiallyCommits() throws Exception {
        AssistantState state = AssistantFixtures.rich();
        service.replace(0, mapper.valueToTree(state));
        var malformed = mapper.valueToTree(state);
        ((tools.jackson.databind.node.ObjectNode) malformed.get("notes").get(0)).put("project", "societe-default");
        HttpResponse<String> invalid = request("PUT", "/api/v1/assistant/state",
                mapper.writeValueAsString(malformed), "\"1\"");
        assertEquals(422, invalid.statusCode(), invalid.body());
        assertEquals(state, service.read().state());
        var forged = AssistantFixtures.revision(1, "Rewritten history", "Impossible");
        AssistantState bad = AssistantFixtures.notes(state, List.of(AssistantFixtures.note(forged, List.of(forged), false)));
        HttpResponse<String> rewrite = request("PUT", "/api/v1/assistant/state",
                mapper.writeValueAsString(bad), "\"1\"");
        assertEquals(409, rewrite.statusCode(), rewrite.body());
        assertEquals(state, service.read().state());
        assertEquals(1, jdbc.queryForObject("SELECT version FROM assistant_state", Long.class));
    }

    @Test
    void simultaneousDatabaseWritersCannotLoseAnUpdate() throws Exception {
        service.read();
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<Boolean> writer = () -> {
                try {
                    transactions.executeWithoutResult(status -> {
                        AssistantStateEntity entity = repository.findById(AssistantStateEntity.ACCOUNT_ID).orElseThrow();
                        await(barrier);
                        entity.replacePayload(mapper.writeValueAsString(AssistantFixtures.rich()));
                        repository.flush();
                    });
                    return true;
                } catch (ObjectOptimisticLockingFailureException exception) {
                    return false;
                }
            };
            var first = executor.submit(writer);
            var second = executor.submit(writer);
            assertEquals(1, (first.get(30, TimeUnit.SECONDS) ? 1 : 0) + (second.get(30, TimeUnit.SECONDS) ? 1 : 0));
        }
        assertEquals(1, service.read().version());
        assertEquals(AssistantFixtures.rich(), service.read().state());
        assertEquals(412, assertThrows(AssistantProblem.class, () -> service.replace(0,
                mapper.valueToTree(AssistantFixtures.rich()))).status());
    }

    @Test
    void simultaneousFirstReadsCreateExactlyOneInitialAggregate() throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<Long> initialize = () -> transactions.execute(status -> {
                assertTrue(repository.findById(AssistantStateEntity.ACCOUNT_ID).isEmpty());
                await(barrier);
                repository.initialize(mapper.writeValueAsString(AssistantState.initial()));
                return repository.findById(AssistantStateEntity.ACCOUNT_ID).orElseThrow().getVersion();
            });
            var first = executor.submit(initialize);
            var second = executor.submit(initialize);
            assertEquals(0, first.get(30, TimeUnit.SECONDS));
            assertEquals(0, second.get(30, TimeUnit.SECONDS));
        }
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM assistant_state", Integer.class));
        assertEquals(AssistantState.initial(), service.read().state());
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private HttpResponse<String> request(String method, String path, String body, String version) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(20));
        if (csrf != null) {
            builder.header("X-CSRF-Token", csrf);
        }
        if (version != null) {
            builder.header("If-Match", version);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private AssistantStateService.StateResponse response(HttpResponse<String> response) {
        return mapper.readValue(response.body(), AssistantStateService.StateResponse.class);
    }
}
