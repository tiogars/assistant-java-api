package fr.tiogars.domaintemplate.api.ai;

import java.io.IOException;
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
import tools.jackson.databind.ObjectMapper;

/**
 * Account-scoped Mistral chat through Spring AI and a separate OpenAI-compatible transcription provider.
 * Untrusted documents are always sent in a separate user message, never merged into the system prompt.
 * No output is ever simulated: when the provider is not configured, callers fail with DEPENDENCY_UNAVAILABLE.
 */
@Component
public class AiClient {
    private static final String UNAVAILABLE = "DEPENDENCY_UNAVAILABLE";

    private final ObjectMapper mapper;
    private final String baseUrl;
    private final String apiKey;
    private final MistralChat mistral;
    private final MistralCredentials credentials;
    private final String transcriptionModel;
    private final Duration timeout;
    private final HttpClient http;

    public AiClient(ObjectMapper mapper, @Value("${app.ai.base-url:}") String baseUrl,
            @Value("${app.ai.api-key:}") String apiKey, MistralChat mistral, MistralCredentials credentials,
            @Value("${app.ai.transcription-model:}") String transcriptionModel,
            @Value("${app.ai.timeout-seconds:120}") long timeoutSeconds) {
        this.mapper = mapper;
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.apiKey = apiKey;
        this.mistral = mistral;
        this.credentials = credentials;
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

    public boolean configured(UUID accountId) {
        return credentials.configured(accountId);
    }

    public boolean transcriptionConfigured() {
        return !baseUrl.isBlank() && transcriptionModel != null && !transcriptionModel.isBlank();
    }

    /** Blocking completion; {@code json} asks for a JSON object answer. */
    public Completion complete(UUID accountId, List<Message> messages, boolean json) {
        return mistral.complete(accountId, messages, json);
    }

    /** Streaming completion; every text fragment is passed to {@code delta}. */
    public Completion stream(UUID accountId, List<Message> messages, Consumer<String> delta) {
        return mistral.stream(accountId, messages, delta);
    }

    public Completion tools(UUID accountId, List<Message> messages,
            List<org.springframework.ai.tool.ToolCallback> tools, Runnable guard, Consumer<Long> usage,
            Consumer<String> delta) {
        return mistral.tools(accountId, messages, tools, guard, usage, delta);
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
