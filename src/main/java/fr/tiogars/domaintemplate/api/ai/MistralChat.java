package fr.tiogars.domaintemplate.api.ai;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.mistralai.MistralAiChatModel;
import org.springframework.ai.mistralai.MistralAiChatOptions;
import org.springframework.ai.mistralai.api.MistralAiApi;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClientException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Spring AI Mistral adapter. Only the fixed provider origin receives decrypted credentials. */
@Component
public class MistralChat {
    private static final String ORIGIN = "https://api.mistral.ai";
    private static final int MAX_OUTPUT = 64_000;
    private final MistralCredentials credentials;
    private final ObjectMapper mapper;
    private final Duration timeout;
    private final String origin;

    @Autowired
    public MistralChat(MistralCredentials credentials, ObjectMapper mapper,
            @Value("${app.ai.timeout-seconds:120}") long timeoutSeconds) {
        this(credentials, mapper, timeoutSeconds, ORIGIN);
    }

    MistralChat(MistralCredentials credentials, ObjectMapper mapper, long timeoutSeconds, String origin) {
        this.credentials = credentials;
        this.mapper = mapper;
        this.timeout = Duration.ofSeconds(timeoutSeconds);
        this.origin = origin;
    }

    public AiClient.Completion complete(UUID accountId, List<AiClient.Message> messages, boolean json) {
        return generate(accountId, messages, json, fragment -> { });
    }

    public AiClient.Completion stream(UUID accountId, List<AiClient.Message> messages, Consumer<String> delta) {
        return generate(accountId, messages, false, delta);
    }

    /** Explicit tool loop: bounded calls, usage for every round, no automatic model-side execution. */
    public AiClient.Completion tools(UUID accountId, List<AiClient.Message> messages, List<ToolCallback> tools,
            Runnable guard, Consumer<Long> usage, Consumer<String> delta) {
        List<org.springframework.ai.chat.messages.Message> history = new ArrayList<>(
                prompt(require(accountId), messages, false).getInstructions());
        Instant deadline = Instant.now().plusSeconds(180);
        StringBuilder text = new StringBuilder();
        int calls = 0;
        long tokens = 0;
        for (int round = 0; round < 6; round++) {
            guard.run();
            if (history.stream().mapToInt(message -> message.toString().length()).sum() > 96_000) {
                throw new ExecutionFailure("CHAT_CONTEXT_LIMIT", false,
                        "Contexte trop volumineux. Commencez un nouvel échange avec une demande plus ciblée.");
            }
            Duration remaining = Duration.between(Instant.now(), deadline);
            if (remaining.isNegative() || remaining.isZero()) {
                throw unavailable();
            }
            MistralCredentials.Credential credential = require(accountId);
            List<ToolCallback> available = round == 0 ? tools.stream()
                    .filter(tool -> !"propose_project_change".equals(tool.getToolDefinition().name())).toList() : tools;
            MistralAiChatOptions options = MistralAiChatOptions.builder().model(credential.model())
                    .maxTokens(4096).toolCallbacks(available)
                    .toolChoice(round == 0 ? MistralAiApi.ChatCompletionRequest.ToolChoice.ANY
                            : MistralAiApi.ChatCompletionRequest.ToolChoice.AUTO).build();
            java.util.concurrent.atomic.AtomicReference<ChatResponse> finalChunk =
                    new java.util.concurrent.atomic.AtomicReference<>();
            Duration roundTimeout = timeout.compareTo(remaining) < 0 ? timeout : remaining;
            try {
                new MessageAggregator().aggregate(model(credential).stream(new Prompt(history, options)),
                        finalChunk::set).timeout(roundTimeout)
                        .takeUntilOther(Mono.delay(roundTimeout).flatMap(elapsed -> Mono.error(unavailable())))
                        .onErrorMap(TimeoutException.class, failure -> unavailable())
                        .doOnNext(chunk -> {
                            if (chunk.getResult() != null) {
                                String fragment = chunk.getResult().getOutput().getText();
                                if (fragment != null && !fragment.isEmpty()) {
                                    if (text.length() + fragment.length() > MAX_OUTPUT) {
                                        throw new ExecutionFailure("AI_OUTPUT_TOO_LARGE", false,
                                                "Réponse Mistral trop volumineuse.");
                                    }
                                    text.append(fragment);
                                    delta.accept(fragment);
                                }
                            }
                        }).blockLast();
            } catch (RestClientException | WebClientException exception) {
                throw providerFailure(exception);
            }
            ChatResponse response = finalChunk.get();
            if (response == null || response.getResult() == null) {
                throw unavailable();
            }
            Integer count = response.getMetadata().getUsage().getTotalTokens();
            long consumed = count == null ? 0 : count;
            usage.accept(consumed);
            tokens += consumed;
            AssistantMessage answer = response.getResult().getOutput();
            String reason = response.getResult().getMetadata().getFinishReason();
            if (!answer.hasToolCalls()) {
                if (!"stop".equalsIgnoreCase(reason) || round == 0) {
                    throw new ExecutionFailure("AI_INVALID_OUTPUT", false,
                            "Le modèle n'a pas terminé une réponse appuyée sur les outils.");
                }
                return text.isEmpty() ? empty() : new AiClient.Completion(text.toString(), tokens);
            }
            if (!"tool_calls".equalsIgnoreCase(reason)) {
                throw new ExecutionFailure("AI_OUTPUT_TRUNCATED", false, "Appel d'outil incomplet.");
            }
            history.add(answer);
            List<ToolResponseMessage.ToolResponse> results = new ArrayList<>();
            for (AssistantMessage.ToolCall call : answer.getToolCalls()) {
                guard.run();
                if (++calls > 12) {
                    throw new ExecutionFailure("CHAT_TOOL_LIMIT", false, "Douze appels d'outils maximum par réponse.");
                }
                ToolCallback tool = available.stream().filter(candidate ->
                        candidate.getToolDefinition().name().equals(call.name())).findFirst()
                        .orElseThrow(() -> new ExecutionFailure("AI_INVALID_OUTPUT", false, "Outil inconnu."));
                results.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), tool.call(call.arguments())));
            }
            history.add(ToolResponseMessage.builder().responses(results).build());
        }
        throw new ExecutionFailure("CHAT_TOOL_LIMIT", false, "Six tours d'outils maximum par réponse.");
    }

    private AiClient.Completion generate(UUID accountId, List<AiClient.Message> messages, boolean json,
            Consumer<String> delta) {
        MistralCredentials.Credential credential = require(accountId);
        Answer answer = new Answer();
        try {
            model(credential).stream(prompt(credential, messages, json))
                    .timeout(timeout)
                    .takeUntilOther(deadline())
                    .onErrorMap(TimeoutException.class, failure -> unavailable())
                    .doOnNext(chunk -> answer.accept(chunk, delta)).blockLast();
        } catch (RestClientException | WebClientException exception) {
            throw providerFailure(exception);
        }
        return answer.completion();
    }

    /** Tests authentication and model visibility, not generation, billing or account ownership. */
    public Map<String, Object> test(UUID accountId) {
        MistralCredentials.Credential credential = credentials.require(accountId);
        HttpRequest request = HttpRequest.newBuilder(URI.create(origin + "/v1/models"))
                .timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + credential.apiKey()).GET()
                .build();
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw apiFailure(response.statusCode());
            }
            JsonNode models = mapper.readTree(response.body()).path("data");
            if (!models.isArray()) {
                throw new ApiProblem(503, "DEPENDENCY_UNAVAILABLE", "Réponse Mistral non conforme.");
            }
            boolean visible = false;
            for (JsonNode model : models.values()) {
                visible |= credential.model().equals(model.path("id").asString());
            }
            if (!visible) {
                throw new ApiProblem(422, "MISTRAL_MODEL_UNAVAILABLE",
                        "Ce modèle n'est pas disponible pour la clé enregistrée.");
            }
            return Map.of("valid", true, "model", credential.model(), "checked_at", Instant.now());
        } catch (IOException exception) {
            throw new ApiProblem(503, "DEPENDENCY_UNAVAILABLE", "Mistral est injoignable.");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ApiProblem(503, "DEPENDENCY_UNAVAILABLE", "Vérification Mistral interrompue.");
        }
    }

    private MistralCredentials.Credential require(UUID accountId) {
        try {
            return credentials.require(accountId);
        } catch (ApiProblem problem) {
            throw new ExecutionFailure(problem.code(), false, problem.getMessage());
        }
    }

    private MistralAiChatModel model(MistralCredentials.Credential credential) {
        MistralAiApi api = MistralAiApi.builder().baseUrl(origin).apiKey(credential.apiKey()).build();
        return MistralAiChatModel.builder().mistralAiApi(api)
                .options(MistralAiChatOptions.builder().model(credential.model()).build())
                .retryTemplate(new RetryTemplate(RetryPolicy.withMaxRetries(0))).build();
    }

    private static Prompt prompt(MistralCredentials.Credential credential, List<AiClient.Message> messages,
            boolean json) {
        List<org.springframework.ai.chat.messages.Message> prompt = messages.stream()
                .<org.springframework.ai.chat.messages.Message>map(message -> switch (message.role()) {
                    case "system" -> new SystemMessage(message.content());
                    case "user" -> new UserMessage(message.content());
                    case "assistant" -> new AssistantMessage(message.content());
                    default -> throw new IllegalArgumentException("Unsupported chat role.");
                }).toList();
        MistralAiChatOptions options = MistralAiChatOptions.builder().model(credential.model()).maxTokens(4096)
                .responseFormat(json ? MistralAiApi.ChatCompletionRequest.ResponseFormat.jsonObject()
                        : MistralAiApi.ChatCompletionRequest.ResponseFormat.text()).build();
        return new Prompt(prompt, options);
    }

    private Mono<Void> deadline() {
        return Mono.delay(timeout).flatMap(elapsed -> Mono.error(unavailable()));
    }

    private static ExecutionFailure providerFailure(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            int status = cause instanceof RestClientResponseException response ? response.getStatusCode().value()
                    : cause instanceof WebClientResponseException response ? response.getStatusCode().value() : 0;
            if (status != 0) {
                ApiProblem problem = apiFailure(status);
                return new ExecutionFailure(problem.code(), status == 429 || status >= 500, problem.getMessage());
            }
        }
        return unavailable();
    }

    private static ApiProblem apiFailure(int status) {
        if (status == 401 || status == 403) {
            return new ApiProblem(422, "MISTRAL_AUTHENTICATION_FAILED",
                    "Mistral refuse cette clé. Vérifiez-la ou remplacez-la dans les paramètres.");
        }
        if (status == 429) {
            return new ApiProblem(429, "RATE_LIMITED", "Mistral limite les appels. Réessayez plus tard.");
        }
        return new ApiProblem(503, "DEPENDENCY_UNAVAILABLE", "Mistral a refusé la requête (" + status + ").");
    }

    private static ExecutionFailure unavailable() {
        return new ExecutionFailure("DEPENDENCY_UNAVAILABLE", true, "Appel Mistral interrompu ou délai dépassé.");
    }

    private static AiClient.Completion empty() {
        throw new ExecutionFailure("AI_EMPTY_OUTPUT", true, "Mistral n'a renvoyé aucun contenu.");
    }

    private static final class Answer {
        private final StringBuilder text = new StringBuilder();
        private long tokens;
        private boolean finished;

        void accept(ChatResponse chunk, Consumer<String> delta) {
            Integer usage = chunk.getMetadata().getUsage().getTotalTokens();
            if (usage != null) {
                tokens = Math.max(tokens, usage);
            }
            if (chunk.getResult() == null) {
                return;
            }
            String reason = chunk.getResult().getMetadata().getFinishReason();
            if (reason != null && !reason.isBlank()) {
                if (!"stop".equalsIgnoreCase(reason)) {
                    throw new ExecutionFailure("AI_OUTPUT_TRUNCATED", false,
                            "Mistral a interrompu la réponse avant sa fin.");
                }
                finished = true;
            }
            String fragment = chunk.getResult().getOutput().getText();
            if (fragment != null && !fragment.isEmpty()) {
                if (text.length() + fragment.length() > MAX_OUTPUT) {
                    throw new ExecutionFailure("AI_OUTPUT_TOO_LARGE", false, "Réponse Mistral trop volumineuse.");
                }
                text.append(fragment);
                delta.accept(fragment);
            }
        }

        AiClient.Completion completion() {
            if (!finished) {
                throw unavailable();
            }
            return text.toString().isBlank() ? empty() : new AiClient.Completion(text.toString(), tokens);
        }
    }
}
