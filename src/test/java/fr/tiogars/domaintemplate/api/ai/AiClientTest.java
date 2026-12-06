package fr.tiogars.domaintemplate.api.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import tools.jackson.databind.ObjectMapper;

class AiClientTest {
    private static final String CHUNK = "data: {\"choices\":[{\"delta\":{\"content\":\"Bonjour\"}}]}\n\n";

    @Test
    void completedStreamReturnsFragmentsAndUsage() throws Exception {
        withStream(CHUNK + "data: {\"choices\":[],\"usage\":{\"total_tokens\":12}}\n\n"
                + "data: [DONE]\n\n", client -> {
                    List<String> deltas = new ArrayList<>();
                    AiClient.Completion result = client.stream(List.of(new AiClient.Message("user", "Salut")),
                            deltas::add);
                    assertEquals(List.of("Bonjour"), deltas);
                    assertEquals("Bonjour", result.text());
                    assertEquals(12, result.tokens());
                });
    }

    @Test
    void truncatedStreamDoesNotClaimSuccessForPartialOutput() throws Exception {
        withStream(CHUNK, client -> {
            ExecutionFailure failure = assertThrows(ExecutionFailure.class,
                    () -> client.stream(List.of(new AiClient.Message("user", "Salut")), fragment -> { }));
            assertEquals("DEPENDENCY_UNAVAILABLE", failure.code());
            assertEquals(true, failure.retryable());
        });
    }

    private void withStream(String body, java.util.function.Consumer<AiClient> test) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        try {
            test.accept(new AiClient(new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort(),
                    "", "test-model", "", 5));
        } finally {
            server.stop(0);
        }
    }
}
