package fr.tiogars.domaintemplate.api.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import tools.jackson.databind.ObjectMapper;

class AiClientTest {
    private static final UUID ACCOUNT = UUID.randomUUID();
    private static final String CHUNK = "data: {\"id\":\"test\",\"created\":1,\"model\":\"test-model\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Bonjour\"}}]}\n\n";
    private static final String END = "data: {\"id\":\"test\",\"created\":1,\"model\":\"test-model\","
            + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
    private final AtomicReference<String> request = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicInteger calls = new AtomicInteger();

    @Test
    void completedStreamReturnsFragmentsAndUsage() throws Exception {
        withStream(CHUNK + "data: {\"id\":\"test\",\"created\":1,\"model\":\"test-model\",\"choices\":[{\"index\":0,"
                + "\"delta\":{},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":7,\"total_tokens\":12}}\n\n"
                + "data: [DONE]\n\n", client -> {
                    List<String> deltas = new ArrayList<>();
                    AiClient.Completion result = client.stream(ACCOUNT, List.of(new AiClient.Message("user", "Salut")),
                            deltas::add);
                    assertEquals(List.of("Bonjour"), deltas);
                    assertEquals("Bonjour", result.text());
                    assertEquals(12, result.tokens());
                    assertEquals("Bearer fake-key-for-test", authorization.get());
                    assertTrue(request.get().contains("\"model\":\"test-model\""), request.get());
                    assertTrue(request.get().contains("\"max_tokens\":4096"), request.get());
                });
    }

    @Test
    void truncatedStreamDoesNotClaimSuccessForPartialOutput() throws Exception {
        withStream(CHUNK, client -> {
            ExecutionFailure failure = assertThrows(ExecutionFailure.class,
                    () -> client.stream(ACCOUNT, List.of(new AiClient.Message("user", "Salut")), fragment -> { }));
            assertEquals("DEPENDENCY_UNAVAILABLE", failure.code());
            assertEquals(true, failure.retryable());
        });
    }

    @Test
    void jsonCompletionUsesTheMistralModelAndRejectsLengthLimitedOutput() throws Exception {
        withStream(CHUNK + "data: {\"id\":\"test\",\"created\":1,\"model\":\"test-model\","
                + "\"choices\":[{\"index\":0,\"delta\":{},"
                + "\"finish_reason\":\"length\"}]}\n\ndata: [DONE]\n\n", client -> {
                    ExecutionFailure failure = assertThrows(ExecutionFailure.class,
                            () -> client.complete(ACCOUNT, List.of(new AiClient.Message("user", "Salut")), true));
                    assertEquals("AI_OUTPUT_TRUNCATED", failure.code());
                    assertTrue(request.get().contains("\"type\":\"json_object\""), request.get());
                });
    }

    @Test
    void refusesInvalidProviderCredentialsWithoutRetryOrReturningTheProviderBody() throws Exception {
        withResponse("/v1/chat/completions", 401, "{\"error\":\"private upstream body\"}", client -> {
            ExecutionFailure failure = assertThrows(ExecutionFailure.class,
                    () -> client.stream(ACCOUNT, List.of(new AiClient.Message("user", "Salut")), fragment -> { }));
            assertEquals("MISTRAL_AUTHENTICATION_FAILED", failure.code());
            assertEquals(false, failure.retryable());
            assertEquals(false, failure.getMessage().contains("private upstream body"));
            assertEquals(1, calls.get());
        });
    }

    @Test
    void keyTestListsModelsWithoutSendingConversationOrClaimingGenerationWasTested() throws Exception {
        withResponse("/v1/models", 200, "{\"data\":[{\"id\":\"test-model\"}]}", client -> {
            assertEquals(true, client.test(ACCOUNT).get("valid"));
            assertEquals("", request.get());
            assertEquals("Bearer fake-key-for-test", authorization.get());
        });
        withResponse("/v1/models", 200, "{\"data\":[{\"id\":\"other-model\"}]}", client ->
                assertEquals("MISTRAL_MODEL_UNAVAILABLE",
                        assertThrows(ApiProblem.class, () -> client.test(ACCOUNT)).code()));
    }

    @Test
    void enforcesTheOutputSizeBoundaryBeforeReportingCompletion() throws Exception {
        withStream(CHUNK.replace("Bonjour", "a".repeat(64_000)) + END, client ->
                assertEquals(64_000, client.complete(ACCOUNT,
                        List.of(new AiClient.Message("user", "Salut")), false).text().length()));
        withStream(CHUNK.replace("Bonjour", "a".repeat(64_001)) + END, client ->
                assertEquals("AI_OUTPUT_TOO_LARGE", assertThrows(ExecutionFailure.class,
                        () -> client.complete(ACCOUNT, List.of(new AiClient.Message("user", "Salut")), false)).code()));
    }

    private void withStream(String body, java.util.function.Consumer<MistralChat> test) throws Exception {
        withResponse("/v1/chat/completions", 200, body, test);
    }

    private void withResponse(String path, int status, String body, java.util.function.Consumer<MistralChat> test)
            throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        calls.set(0);
        server.createContext(path, exchange -> {
            calls.incrementAndGet();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            request.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getResponseHeaders().set("Content-Type", path.endsWith("models") || status != 200
                    ? "application/json" : "text/event-stream");
            exchange.sendResponseHeaders(status, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        try {
            MistralCredentials credentials = mock(MistralCredentials.class);
            when(credentials.require(ACCOUNT)).thenReturn(new MistralCredentials.Credential("fake-key-for-test",
                    "test-model"));
            test.accept(new MistralChat(credentials, new ObjectMapper(), 5,
                    "http://127.0.0.1:" + server.getAddress().getPort()));
        } finally {
            server.stop(0);
        }
    }
}
