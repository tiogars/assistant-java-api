package fr.tiogars.domaintemplate.api.ai;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Minimal client for an OpenAI-compatible provider ({@code /chat/completions}, {@code /audio/transcriptions}).
 * Untrusted documents are always sent in a separate user message, never merged into the system prompt.
 * No output is ever simulated: when the provider is not configured, callers fail with DEPENDENCY_UNAVAILABLE.
 */
@Component
public class AiClient {
    private static final String UNAVAILABLE = "DEPENDENCY_UNAVAILABLE";

    private final ObjectMapper mapper;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final String transcriptionModel;
    private final Duration timeout;
    private final HttpClient http;

    public AiClient(ObjectMapper mapper, @Value("${app.ai.base-url:}") String baseUrl,
            @Value("${app.ai.api-key:}") String apiKey, @Value("${app.ai.model:}") String model,
            @Value("${app.ai.transcription-model:}") String transcriptionModel,
            @Value("${app.ai.timeout-seconds:120}") long timeoutSeconds) {
        this.mapper = mapper;
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.apiKey = apiKey;
        this.model = model;
        this.transcriptionModel = transcriptionModel;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** One chat message (role = system | user | assistant). */
    public record Message(String role, String content) {
    }

    /** Provider answer and the tokens consumed (0 when the provider does not report usage). */
    public record Completion(String text, long tokens) {
    }

    public boolean configured() {
        return !baseUrl.isBlank() && model != null && !model.isBlank();
    }

    public boolean transcriptionConfigured() {
        return !baseUrl.isBlank() && transcriptionModel != null && !transcriptionModel.isBlank();
    }

    public String providerName() {
        return configured() ? URI.create(baseUrl).getHost() + " / " + model : "non configuré";
    }

    /** Blocking completion; {@code json} asks for a JSON object answer. */
    public Completion complete(List<Message> messages, boolean json) {
        requireConfigured();
        ObjectNode body = request(messages, false);
        if (json) {
            body.putObject("response_format").put("type", "json_object");
        }
        HttpResponse<String> response = send(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)),
                "/chat/completions", "application/json", HttpResponse.BodyHandlers.ofString());
        JsonNode answer = mapper.readTree(response.body());
        String text = answer.path("choices").path(0).path("message").path("content").asString("");
        if (text.isBlank()) {
            throw new ExecutionFailure("AI_EMPTY_OUTPUT", true, "Le fournisseur IA n'a renvoyé aucun contenu.");
        }
        return new Completion(text, answer.path("usage").path("total_tokens").asLong(0));
    }

    /** Streaming completion; every text fragment is passed to {@code delta}. */
    public Completion stream(List<Message> messages, Consumer<String> delta) {
        requireConfigured();
        ObjectNode body = request(messages, true);
        body.putObject("stream_options").put("include_usage", true);
        HttpResponse<InputStream> response = send(
                HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)), "/chat/completions",
                "application/json", HttpResponse.BodyHandlers.ofInputStream());
        StringBuilder text = new StringBuilder();
        long tokens = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(),
                StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            while (line != null && !"data: [DONE]".equals(line.strip())) {
                if (line.startsWith("data:")) {
                    JsonNode chunk = mapper.readTree(line.substring(5).strip());
                    String fragment = chunk.path("choices").path(0).path("delta").path("content").asString("");
                    if (!fragment.isEmpty()) {
                        text.append(fragment);
                        delta.accept(fragment);
                    }
                    tokens = Math.max(tokens, chunk.path("usage").path("total_tokens").asLong(0));
                }
                line = reader.readLine();
            }
            if (line == null) {
                throw new ExecutionFailure(UNAVAILABLE, true, "Flux IA interrompu avant la fin du résultat.");
            }
        } catch (IOException exception) {
            throw new ExecutionFailure(UNAVAILABLE, true, "Flux IA interrompu.");
        }
        if (text.isEmpty()) {
            throw new ExecutionFailure("AI_EMPTY_OUTPUT", true, "Le fournisseur IA n'a renvoyé aucun contenu.");
        }
        return new Completion(text.toString(), tokens);
    }

    /** Speech to text through {@code /audio/transcriptions} (multipart). */
    public String transcribe(byte[] audio, String mediaType, String fileName) {
        if (!transcriptionConfigured()) {
            throw new ExecutionFailure(UNAVAILABLE, true, "Aucun service de transcription n'est configuré.");
        }
        String boundary = "----assistant" + UUID.randomUUID();
        List<byte[]> parts = new ArrayList<>();
        parts.add(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n" + transcriptionModel
                + "\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + fileName.replace("\"", "").replace("\r", "").replace("\n", "")
                + "\"\r\nContent-Type: " + mediaType + "\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        parts.add(audio);
        parts.add(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> response = send(HttpRequest.BodyPublishers.ofByteArrays(parts),
                "/audio/transcriptions", "multipart/form-data; boundary=" + boundary,
                HttpResponse.BodyHandlers.ofString());
        String text = mapper.readTree(response.body()).path("text").asString("").strip();
        if (text.isEmpty()) {
            throw new ExecutionFailure("TRANSCRIPTION_EMPTY", false, "Aucune parole n'a été reconnue.");
        }
        return text;
    }

    private void requireConfigured() {
        if (!configured()) {
            throw new ExecutionFailure(UNAVAILABLE, true, "Aucun fournisseur IA n'est configuré sur le serveur.");
        }
    }

    private ObjectNode request(List<Message> messages, boolean stream) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);
        body.put("stream", stream);
        ArrayNode list = body.putArray("messages");
        for (Message message : messages) {
            list.addObject().put("role", message.role()).put("content", message.content());
        }
        return body;
    }

    private <T> HttpResponse<T> send(HttpRequest.BodyPublisher publisher, String path, String contentType,
            HttpResponse.BodyHandler<T> handler) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(timeout)
                .header("Content-Type", contentType).POST(publisher);
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        try {
            HttpResponse<T> response = http.send(builder.build(), handler);
            int status = response.statusCode();
            if (status == 429) {
                throw new ExecutionFailure("RATE_LIMITED", true, "Le fournisseur IA limite les appels.");
            }
            if (status >= 400) {
                throw new ExecutionFailure(UNAVAILABLE, status >= 500, "Le fournisseur IA a refusé la requête ("
                        + status + ").");
            }
            return response;
        } catch (IOException exception) {
            throw new ExecutionFailure(UNAVAILABLE, true, "Fournisseur IA injoignable.");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ExecutionFailure(UNAVAILABLE, true, "Appel IA interrompu.");
        }
    }
}
