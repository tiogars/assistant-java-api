package fr.tiogars.domaintemplate.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import fr.tiogars.domaintemplate.api.ai.AiClient;
import fr.tiogars.domaintemplate.api.ai.MistralChat;
import fr.tiogars.domaintemplate.api.ai.MistralCredentials;
import fr.tiogars.domaintemplate.api.execution.ExecutionWorker;
import fr.tiogars.domaintemplate.api.privacy.ExportArchive;
import tools.jackson.databind.JsonNode;

@TestPropertySource(properties = {
        "app.ai.encryption-key=AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
})
class MistralCredentialsApiTest extends ApiIntegrationTest {
    private static final String ROUTE = "/api/v1/me/ai/mistral";
    private static final String SETTINGS = "{\"api_key\":\"fake-mistral-key\",\"model\":\"mistral-small-latest\"}";

    @Autowired
    private MistralCredentials credentials;

    @Autowired
    private ExecutionWorker worker;

    @Autowired
    private ExportArchive archive;

    @MockitoBean
    private MistralChat chat;

    @AfterEach
    void removeCredential() {
        jdbc.update("DELETE FROM mistral_credential WHERE account_id = ?", accountId());
    }

    @Test
    void storesOnlyCiphertextAndReturnsOnlyMetadataWithConcurrencyControl() throws Exception {
        Response initial = call("GET", ROUTE, null);
        assertEquals(200, initial.status(), initial.raw().body());
        assertFalse(initial.json().get("configured").booleanValue());
        assertEquals("\"1\"", initial.header("ETag"));
        assertEquals(428, call("PUT", ROUTE, SETTINGS).status());
        assertEquals(422, call("PUT", ROUTE, SETTINGS.replace("\"model\"", "\"unknown\""), "\"1\"").status());
        Response saved = call("PUT", ROUTE, SETTINGS, "\"1\"");
        assertEquals(200, saved.status(), saved.raw().body());
        assertEquals("\"2\"", saved.header("ETag"));
        assertTrue(saved.json().get("configured").booleanValue());
        assertFalse(saved.raw().body().contains("fake-mistral-key"));
        byte[] encrypted = jdbc.queryForObject("SELECT encrypted_key FROM mistral_credential WHERE account_id = ?",
                byte[].class, accountId());
        assertNotNull(encrypted);
        assertFalse(new String(encrypted, StandardCharsets.UTF_8).contains("fake-mistral-key"));
        assertEquals("fake-mistral-key", credentials.require(accountId()).apiKey());
        assertFalse(credentials.configured(access.account("other-account").accountId()));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM audit_event WHERE action LIKE 'mistral.%' "
                + "AND metadata::text LIKE '%fake-mistral-key%'", Integer.class));
        assertFalse(new String(archive.account(accountId()), StandardCharsets.ISO_8859_1).contains("mistral_credential"));
        assertEquals(412, call("PUT", ROUTE, SETTINGS, "\"1\"").status());
        assertEquals(200, call("DELETE", ROUTE, null, "\"2\"").status());
        assertFalse(call("GET", ROUTE, null).json().get("configured").booleanValue());
        assertEquals(412, call("PUT", ROUTE, SETTINGS, "\"2\"").status());
        assertEquals(200, call("PUT", ROUTE, SETTINGS, "\"3\"").status());
    }

    @Test
    void requiresSessionCsrfAndRecentAuthenticationForSecretChanges() throws Exception {
        call("GET", ROUTE, null);
        String token = csrf;
        csrf = null;
        assertEquals(403, call("PUT", ROUTE, SETTINGS, "\"1\"").status());
        csrf = token;
        jdbc.update("UPDATE public.spring_session_attributes SET attribute_bytes = ? WHERE attribute_name = ?",
                serializedTime(System.currentTimeMillis() - java.time.Duration.ofMinutes(10).toMillis()),
                "account.loginTime");
        Response expired = call("PUT", ROUTE, SETTINGS, "\"1\"");
        assertEquals("REAUTHENTICATION_REQUIRED", expired.code(), expired.raw().body());
        assertEquals(200, call("POST", "/api/v1/auth/reauthenticate",
                "{\"password\":\"" + PASSWORD + "\"}").status());
        assertEquals(200, call("PUT", ROUTE, SETTINGS, "\"1\"").status());
        assertEquals(204, call("POST", "/api/v1/auth/logout", "{}").status());
        assertEquals(401, call("GET", ROUTE, null).status());
    }

    @Test
    void persistedConversationUsesTheRequestingAccountsCredentialAndChecksConsentAgain() throws Exception {
        UUID workspace = freshWorkspace();
        String conversation = call("POST", w(workspace) + "/conversations",
                "{\"title\":\"Discussion Mistral\"}").json().get("id").asString();
        String messages = w(workspace) + "/conversations/" + conversation + "/messages";
        call("GET", ROUTE, null);
        call("PUT", ROUTE, SETTINGS, "\"1\"");
        assertEquals(403, call("POST", messages, "{\"text\":\"Bonjour\"}").status());
        allowAi(workspace, "2026-01");
        doAnswer(invocation -> {
            List<AiClient.Message> prompt = invocation.getArgument(1);
            assertEquals("Bonjour", prompt.getLast().content());
            return streamed(invocation, "Réponse de test", 12);
        }).when(chat).tools(eq(accountId()), any(), any(), any(), any(), any());
        Response posted = call("POST", messages, "{\"text\":\"Bonjour\"}");
        assertEquals(202, posted.status(), posted.raw().body());
        UUID execution = UUID.fromString(posted.json().get("execution").get("id").asString());
        assertTrue(worker.run(execution));
        JsonNode transcript = call("GET", messages, null).json().get("items");
        assertEquals("completed", transcript.get(1).get("status").asString());
        assertEquals("Réponse de test", transcript.get(1).get("text").asString());
        assertEquals(12L, jdbc.queryForObject("SELECT used FROM quota_counter WHERE workspace_id = ? "
                + "AND resource = 'ai_tokens'", Long.class, workspace));
        Response queued = call("POST", messages, "{\"text\":\"Encore\"}");
        call("POST", w(workspace) + "/consents",
                "{\"purpose\":\"ai_processing\",\"policy_version\":\"2026-01\",\"granted\":false}");
        assertTrue(worker.run(UUID.fromString(queued.json().get("execution").get("id").asString())));
        assertEquals("failed", call("GET", messages, null).json().get("items").get(3).get("status").asString());
        call("POST", w(workspace) + "/consents",
                "{\"purpose\":\"ai_processing\",\"policy_version\":\"2026-01\",\"granted\":true}");
        queued = call("POST", messages, "{\"text\":\"Après consentement\"}");
        call("DELETE", ROUTE, null, "\"2\"");
        assertTrue(worker.run(UUID.fromString(queued.json().get("execution").get("id").asString())));
        assertEquals("failed", call("GET", messages, null).json().get("items").get(5).get("status").asString());
        assertEquals(503, call("POST", messages, "{\"text\":\"Sans clé\"}").status());
        verify(chat, times(1)).tools(eq(accountId()), any(), any(), any(), any(), any());
    }

    @Test
    void sendsOnlyTheLatestTwentyCompletedMessagesFromTheSelectedConversation() throws Exception {
        UUID workspace = freshWorkspace();
        String conversation = call("POST", w(workspace) + "/conversations",
                "{\"title\":\"Contexte\"}").json().get("id").asString();
        String other = call("POST", w(workspace) + "/conversations",
                "{\"title\":\"Autre contexte\"}").json().get("id").asString();
        insertMessage(workspace, UUID.fromString(other), 1, "outside-context", "completed");
        for (int sequence = 1; sequence <= 25; sequence++) {
            insertMessage(workspace, UUID.fromString(conversation), sequence, "history-" + sequence, "completed");
        }
        insertMessage(workspace, UUID.fromString(conversation), 26, "failed-content", "failed");
        call("GET", ROUTE, null);
        call("PUT", ROUTE, SETTINGS, "\"1\"");
        allowAi(workspace, "2026-01");
        doAnswer(invocation -> {
            List<AiClient.Message> prompt = invocation.getArgument(1);
            assertEquals(22, prompt.size(), "system, untrusted project metadata and twenty completed messages");
            assertEquals("system", prompt.getFirst().role());
            assertEquals("history-7", prompt.get(2).content());
            assertEquals("current-message", prompt.getLast().content());
            assertFalse(prompt.stream().anyMatch(message -> message.content().equals("outside-context")
                    || message.content().equals("failed-content") || message.content().equals("history-6")));
            return streamed(invocation, "Answer", 10);
        }).when(chat).tools(eq(accountId()), any(), any(), any(), any(), any());
        Response posted = call("POST", w(workspace) + "/conversations/" + conversation + "/messages",
                "{\"text\":\"current-message\"}");
        assertEquals(202, posted.status(), posted.raw().body());
        assertTrue(worker.run(UUID.fromString(posted.json().get("execution").get("id").asString())));
        verify(chat).tools(eq(accountId()), any(), any(), any(), any(), any());
    }

    @Test
    void namesAnUntitledConversationOnceTheSubjectIsUnderstood() throws Exception {
        UUID workspace = freshWorkspace();
        Response created = call("POST", w(workspace) + "/conversations", "{}");
        assertEquals(201, created.status(), created.raw().body());
        assertEquals("Nouvelle discussion", created.json().get("title").asString());
        assertTrue(created.json().get("title_pending").booleanValue());
        String conversation = created.json().get("id").asString();
        String messages = w(workspace) + "/conversations/" + conversation + "/messages";
        call("GET", ROUTE, null);
        call("PUT", ROUTE, SETTINGS, "\"1\"");
        allowAi(workspace, "2026-01");
        doAnswer(invocation -> streamed(invocation, "Réponse", 5)).when(chat).tools(eq(accountId()), any(),
                any(), any(), any(), any());
        doAnswer(invocation -> {
            List<AiClient.Message> prompt = invocation.getArgument(1);
            return prompt.getLast().content().contains("tarte")
                    ? new AiClient.Completion("{\"title\":\"« Recette de la tarte aux pommes. »\"}", 3)
                    : new AiClient.Completion("{\"title\":\"\"}", 2);
        }).when(chat).complete(eq(accountId()), any(), eq(true));
        Response hello = call("POST", messages, "{\"text\":\"Bonjour\"}");
        assertTrue(worker.run(UUID.fromString(hello.json().get("execution").get("id").asString())));
        JsonNode unclear = call("GET", w(workspace) + "/conversations/" + conversation, null).json();
        assertEquals("Nouvelle discussion", unclear.get("title").asString());
        assertTrue(unclear.get("title_pending").booleanValue());
        Response topic = call("POST", messages, "{\"text\":\"Comment réussir une tarte aux pommes ?\"}");
        assertTrue(worker.run(UUID.fromString(topic.json().get("execution").get("id").asString())));
        JsonNode named = call("GET", w(workspace) + "/conversations/" + conversation, null).json();
        assertEquals("Recette de la tarte aux pommes", named.get("title").asString());
        assertFalse(named.get("title_pending").booleanValue());
        Response again = call("POST", messages, "{\"text\":\"Et la pâte ?\"}");
        assertTrue(worker.run(UUID.fromString(again.json().get("execution").get("id").asString())));
        verify(chat, times(2)).complete(eq(accountId()), any(), eq(true));
        assertFalse(call("POST", w(workspace) + "/conversations", "{\"title\":\"Nommée\"}").json()
                .get("title_pending").booleanValue());
    }

    @Test
    void aQueuedChatReadsOnlyItsProjectsAndPersistsReopenableCitations() throws Exception {
        UUID workspace = freshWorkspace();
        String conversation = call("POST", w(workspace) + "/conversations", "{\"title\":\"Documents\"}")
                .json().path("id").asString();
        String foreign = call("POST", w(workspace) + "/projects", "{\"name\":\"Non inclus\"}")
                .json().path("id").asString();
        String hidden = call("POST", w(workspace) + "/notes",
                "{\"project_id\":\"" + foreign + "\",\"title\":\"INTERDIT\",\"blocks\":[]}")
                .json().path("id").asString();
        String note = call("POST", w(workspace) + "/notes", """
                {"title":"Contrat","blocks":[{"id":"%s","type":"text","text":"Montant SENTINELLE 42 euros"}]}
                """.formatted(UUID.randomUUID())).json().path("id").asString();
        call("GET", ROUTE, null);
        call("PUT", ROUTE, SETTINGS, "\"1\"");
        allowAi(workspace, "2026-01");
        doAnswer(invocation -> {
            List<org.springframework.ai.tool.ToolCallback> callbacks = invocation.getArgument(2);
            var search = callbacks.stream().filter(tool -> tool.getToolDefinition().name().equals("search_project_data"))
                    .findFirst().orElseThrow();
            var read = callbacks.stream().filter(tool -> tool.getToolDefinition().name().equals("read_project_data"))
                    .findFirst().orElseThrow();
            JsonNode results = mapper.readTree(search.call("{\"type\":\"note\",\"query\":\"SENTINELLE\",\"offset\":0}"));
            assertEquals(1, results.path("items").size());
            assertEquals(note, results.path("items").get(0).path("id").asString());
            JsonNode denied = mapper.readTree(read.call(
                    "{\"type\":\"note\",\"id\":\"" + hidden + "\",\"offset\":0}"));
            assertEquals("NOT_FOUND", denied.path("error").path("code").asString());
            JsonNode source = mapper.readTree(read.call(
                    "{\"type\":\"note\",\"id\":\"" + note + "\",\"offset\":0}"));
            assertEquals("S1", source.path("source_id").asString());
            assertTrue(source.path("text").asString().contains("42 euros"));
            return streamed(invocation, "Le contrat indique 42 euros [S1].", 14);
        }).when(chat).tools(eq(accountId()), any(), any(), any(), any(), any());
        String path = w(workspace) + "/conversations/" + conversation + "/messages";
        Response posted = call("POST", path, "{\"text\":\"Quel montant dans mon contrat ?\"}");
        assertEquals(202, posted.status(), posted.raw().body());
        assertTrue(worker.run(UUID.fromString(posted.json().path("execution").path("id").asString())));
        JsonNode answer = call("GET", path, null).json().path("items").get(1);
        assertEquals("completed", answer.path("status").asString());
        assertEquals("Le contrat indique 42 euros [S1].", answer.path("text").asString());
        assertEquals(note, answer.path("sources").get(0).path("id").asString());
        String citation = w(workspace) + "/messages/" + answer.path("id").asString() + "/sources/0";
        assertTrue(call("GET", citation, null).json().path("text").asString().contains("42 euros"));
        jdbc.update("UPDATE note SET deleted_at = now() WHERE id = ?::uuid", note);
        assertEquals(404, call("GET", citation, null).status());
    }

    private void insertMessage(UUID workspace, UUID conversation, int sequence, String text, String status) {
        jdbc.update("INSERT INTO message (id, workspace_id, conversation_id, sequence_no, role, text, status) "
                + "VALUES (?, ?, ?, ?, 'user', ?, ?)", UUID.randomUUID(), workspace, conversation, sequence, text,
                status);
    }

    private static AiClient.Completion streamed(org.mockito.invocation.InvocationOnMock invocation,
            String text, long tokens) {
        Runnable guard = invocation.getArgument(3);
        Consumer<Long> usage = invocation.getArgument(4);
        Consumer<String> delta = invocation.getArgument(5);
        guard.run();
        delta.accept(text);
        usage.accept(tokens);
        return new AiClient.Completion(text, tokens);
    }

    private static byte[] serializedTime(long time) throws java.io.IOException {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.io.ObjectOutputStream output = new java.io.ObjectOutputStream(bytes)) {
            output.writeObject(time);
        }
        return bytes.toByteArray();
    }
}
