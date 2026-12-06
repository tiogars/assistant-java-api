package fr.tiogars.domaintemplate.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;

import fr.tiogars.domaintemplate.api.ai.AiGate;
import fr.tiogars.domaintemplate.api.artifacts.DiagramSvg;
import fr.tiogars.domaintemplate.api.artifacts.PdfArtifacts;
import fr.tiogars.domaintemplate.api.conversation.QuickActionHandler;
import fr.tiogars.domaintemplate.api.execution.ExecutionHandler;
import fr.tiogars.domaintemplate.api.execution.ExecutionWorker;
import fr.tiogars.domaintemplate.api.files.FileRetention;
import fr.tiogars.domaintemplate.api.privacy.PrivacyHandler;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Reauth;
import fr.tiogars.domaintemplate.domains.auth.services.SessionValidityFilter;
import tools.jackson.databind.JsonNode;

class ConversationFilesPrivacyApiTest extends ApiIntegrationTest {
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D};
    private static final String CODE = "code";

    @Autowired
    private AiGate gate;
    @Autowired
    private QuickActionHandler quickActions;
    @Autowired
    private PrivacyHandler privacy;
    @Autowired
    private FileRetention retention;
    @Autowired
    private ExecutionWorker worker;

    private JsonNode declare(UUID workspace, String type, long size) throws Exception {
        Response declared = call("POST", w(workspace) + "/files", "{\"name\":\"image.png\",\"media_type\":\""
                + type + "\",\"size_bytes\":" + size + ",\"purpose\":\"attachment\"}");
        assertEquals(201, declared.status(), declared.raw().body());
        return declared.json();
    }

    private HttpResponse<byte[]> upload(String uploadUrl, byte[] content) throws Exception {
        return raw(HttpRequest.newBuilder(URI.create(url(uploadUrl))).header("Content-Type",
                "application/octet-stream").PUT(HttpRequest.BodyPublishers.ofByteArray(content)));
    }

    private UUID cleanFile(UUID workspace) throws Exception {
        JsonNode declared = declare(workspace, "image/png", PNG.length);
        assertEquals(204, upload(declared.path("upload_url").asString(), PNG).statusCode());
        String id = declared.path("file").path("id").asString();
        Response completed = call("POST", w(workspace) + "/files/" + id + "/complete", "{}");
        assertEquals(200, completed.status(), completed.raw().body());
        assertEquals("clean", completed.json().path("state").asString());
        return UUID.fromString(id);
    }

    @Test
    void fileUploadScanContentAndDeletion() throws Exception {
        UUID workspace = freshWorkspace();
        JsonNode declared = declare(workspace, "image/png", PNG.length);
        String id = declared.path("file").path("id").asString();
        assertEquals("pending_upload", declared.path("file").path("state").asString());
        String uploadUrl = declared.path("upload_url").asString();
        assertTrue(uploadUrl.contains("token="));

        HttpResponse<byte[]> forged = upload(w(workspace) + "/files/" + id + "/upload?token=forged", PNG);
        assertEquals(403, forged.statusCode());
        assertEquals(204, upload(uploadUrl, PNG).statusCode());
        Response notClean = call("GET", w(workspace) + "/files/" + id + "/content", null);
        assertEquals(409, notClean.status());

        Response completed = call("POST", w(workspace) + "/files/" + id + "/complete", "{}");
        assertEquals("clean", completed.json().path("state").asString());
        assertEquals(64, completed.json().path("sha256").asString().length());
        assertEquals("clean", call("POST", w(workspace) + "/files/" + id + "/complete", "{}").json()
                .path("state").asString());
        assertEquals(PNG.length, jdbc.queryForObject("SELECT storage_used_bytes FROM workspace WHERE id = ?",
                Long.class, workspace));

        HttpResponse<byte[]> content = raw(HttpRequest.newBuilder(URI.create(url(w(workspace) + "/files/" + id
                + "/content"))).GET());
        assertEquals(200, content.statusCode());
        assertArrayEquals(PNG, content.body());
        assertEquals("nosniff", content.headers().firstValue("X-Content-Type-Options").orElseThrow());
        assertTrue(content.headers().firstValue("Content-Security-Policy").orElseThrow().contains("sandbox"));
        assertTrue(content.headers().firstValue("Content-Disposition").orElseThrow().contains("image.png"));
        assertEquals(1, call("GET", w(workspace) + "/files?state=clean", null).json().path("items").size());

        UUID conversation = UUID.fromString(call("POST", w(workspace) + "/conversations", "{\"title\":\"Pièces\"}")
                .json().path("id").asString());
        UUID message = UUID.randomUUID();
        jdbc.update("INSERT INTO message (id, workspace_id, conversation_id, sequence_no, role, text, status) "
                + "VALUES (?, ?, ?, 1, 'user', 'voir pièce', 'completed')", message, workspace, conversation);
        jdbc.update("INSERT INTO message_file (workspace_id, message_id, file_id) VALUES (?, ?, ?)", workspace,
                message, UUID.fromString(id));
        Response inUse = call("DELETE", w(workspace) + "/files/" + id, null);
        assertEquals(409, inUse.status());
        assertEquals("FILE_IN_USE", inUse.code());
        jdbc.update("DELETE FROM message_file WHERE message_id = ?", message);
        assertEquals(204, call("DELETE", w(workspace) + "/files/" + id, null).status());
        assertEquals(404, call("GET", w(workspace) + "/files/" + id, null).status());

        jdbc.update("UPDATE file SET deleted_at = now() - interval '31 days' WHERE id = ?", UUID.fromString(id));
        assertTrue(retention.purge() >= 1);
        assertEquals(0L, jdbc.queryForObject("SELECT storage_used_bytes FROM workspace WHERE id = ?", Long.class,
                workspace));
    }

    @Test
    void fileLimitsQuotaAndRejectedScan() throws Exception {
        UUID workspace = freshWorkspace();
        Response tooLarge = call("POST", w(workspace) + "/files", "{\"name\":\"a.png\",\"media_type\":\"image/png\","
                + "\"size_bytes\":" + (25L * 1024 * 1024 + 1) + ",\"purpose\":\"attachment\"}");
        assertEquals(413, tooLarge.status());
        assertEquals("PAYLOAD_TOO_LARGE", tooLarge.code());
        Response video = call("POST", w(workspace) + "/files", "{\"name\":\"v.mp4\",\"media_type\":\"video/mp4\","
                + "\"size_bytes\":" + 50L * 1024 * 1024 + ",\"purpose\":\"attachment\"}");
        assertEquals(201, video.status());
        Response html = call("POST", w(workspace) + "/files", "{\"name\":\"a.html\",\"media_type\":\"text/html\","
                + "\"size_bytes\":10,\"purpose\":\"attachment\"}");
        assertEquals(415, html.status());

        jdbc.update("UPDATE workspace SET storage_used_bytes = storage_limit_bytes - 100 WHERE id = ?", workspace);
        Response quota = call("POST", w(workspace) + "/files", "{\"name\":\"a.png\",\"media_type\":\"image/png\","
                + "\"size_bytes\":200,\"purpose\":\"attachment\"}");
        assertEquals(409, quota.status());
        assertEquals("QUOTA_EXCEEDED", quota.code());
        jdbc.update("UPDATE workspace SET storage_used_bytes = 0 WHERE id = ?", workspace);

        byte[] fake = "<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8);
        JsonNode declared = declare(workspace, "image/png", fake.length);
        String id = declared.path("file").path("id").asString();
        assertEquals(413, upload(declared.path("upload_url").asString(), new byte[fake.length + 1]).statusCode());
        assertEquals(204, upload(declared.path("upload_url").asString(), fake).statusCode());
        Response rejected = call("POST", w(workspace) + "/files/" + id + "/complete", "{}");
        assertEquals("rejected", rejected.json().path("state").asString(), rejected.raw().body());
        assertEquals(409, call("GET", w(workspace) + "/files/" + id + "/content", null).status());
        assertEquals(0L, jdbc.queryForObject("SELECT storage_used_bytes FROM workspace WHERE id = ?", Long.class,
                workspace));
    }

    @Test
    void conversationsMessagesAndAiPreconditions() throws Exception {
        UUID workspace = freshWorkspace();
        Response created = call("POST", w(workspace) + "/conversations", "{\"title\":\"Plan\",\"subject\":\"projet\"}");
        assertEquals(201, created.status(), created.raw().body());
        String id = created.json().path("id").asString();
        assertEquals(defaultProject(workspace).toString(), created.json().path("project_id").asString());
        assertEquals(428, call("PATCH", w(workspace) + "/conversations/" + id, "{\"title\":\"x\"}").status());
        Response renamed = call("PATCH", w(workspace) + "/conversations/" + id, "{\"title\":\"Plan 2\"}", "\"1\"");
        assertEquals(200, renamed.status(), renamed.raw().body());
        assertEquals(2, renamed.json().path("version").asLong());
        assertEquals(422, call("PATCH", w(workspace) + "/conversations/" + id, "{\"project_id\":\""
                + UUID.randomUUID() + "\"}", "\"2\"").status());
        assertEquals(1, call("GET", w(workspace) + "/conversations?subject=projet", null).json().path("items").size());

        String message = "{\"text\":\"Bonjour\",\"file_ids\":[]}";
        Response disabled = call("POST", w(workspace) + "/conversations/" + id + "/messages", message);
        assertEquals(403, disabled.status());
        assertEquals("AI_DISABLED", disabled.code());
        allowAi(workspace, gate.policyVersion());
        Response unavailable = call("POST", w(workspace) + "/conversations/" + id + "/messages", message);
        assertEquals(503, unavailable.status());
        assertEquals("DEPENDENCY_UNAVAILABLE", unavailable.code());
        assertEquals(0, call("GET", w(workspace) + "/conversations/" + id + "/messages", null).json()
                .path("items").size());

        jdbc.update("UPDATE project SET archived_at = now() WHERE id = ?", defaultProject(workspace));
        Response archived = call("POST", w(workspace) + "/conversations", "{\"title\":\"Archivé\"}");
        assertEquals(409, archived.status());
        assertEquals("PROJECT_ARCHIVED", archived.code());
        jdbc.update("UPDATE project SET archived_at = NULL WHERE id = ?", defaultProject(workspace));

        assertEquals(204, call("DELETE", w(workspace) + "/conversations/" + id, null).status());
        assertEquals(404, call("GET", w(workspace) + "/conversations/" + id, null).status());
    }

    @Test
    void quickActionArtifactsAreRenderedStoredAndDownloadable() throws Exception {
        UUID workspace = freshWorkspace();
        String conversation = call("POST", w(workspace) + "/conversations", "{\"title\":\"Rapport\"}").json()
                .path("id").asString();
        UUID message = UUID.randomUUID();
        jdbc.update("INSERT INTO message (id, workspace_id, conversation_id, sequence_no, role, text, status) "
                + "VALUES (?, ?, ?, 1, 'assistant', 'Réponse détaillée\nDeuxième ligne', 'completed')", message,
                workspace, UUID.fromString(conversation));
        Response list = call("GET", w(workspace) + "/conversations/" + conversation + "/messages", null);
        assertTrue(list.json().path("items").get(0).path("capabilities").path("quick_actions").toString()
                .contains("pdf"));
        Response wrongTarget = call("POST", w(workspace) + "/messages/" + message + "/quick-actions",
                "{\"action\":\"improve_prompt\"}");
        assertEquals(422, wrongTarget.status());
        Response queued = call("POST", w(workspace) + "/messages/" + message + "/quick-actions",
                "{\"action\":\"pdf\",\"options\":{\"language\":\"fr\"}}");
        assertEquals(202, queued.status(), queued.raw().body());
        UUID pdfExecution = UUID.fromString(queued.json().path("execution_id").asString());
        JsonNode pdfResult = quickActions.run(job(workspace, pdfExecution, "pdf",
                "{\"message_id\":\"" + message + "\"}"));
        String pdfArtifact = pdfResult.path("artifact_ids").get(0).asString();
        HttpResponse<byte[]> pdf = raw(HttpRequest.newBuilder(URI.create(url(w(workspace) + "/artifacts/"
                + pdfArtifact + "/download"))).GET());
        assertEquals(200, pdf.statusCode());
        assertEquals("%PDF", new String(pdf.body(), 0, 4, StandardCharsets.US_ASCII));

        UUID presentationExecution = execution(workspace, "presentation");
        quickActions.presentationArtifact(job(workspace, presentationExecution, "presentation", "{}"), "Bilan",
                List.of(new PdfArtifacts.Slide("Contexte", List.of("Point 1", "Point 2")),
                        new PdfArtifacts.Slide("Suite", List.of("Point 3"))));
        UUID diagramExecution = execution(workspace, "diagram");
        UUID diagram = quickActions.diagramArtifact(job(workspace, diagramExecution, "diagram", "{}"),
                "<script>x</script>", List.of(new DiagramSvg.Node("a", "Début <b>"), new DiagramSvg.Node("b", "Fin")),
                List.of(new DiagramSvg.Edge("a", "b", "puis")));
        Response artifacts = call("GET", w(workspace) + "/artifacts", null);
        assertEquals(3, artifacts.json().path("items").size());
        Response diagramView = call("GET", w(workspace) + "/artifacts/" + diagram, null);
        assertEquals("image/svg+xml", diagramView.json().path("media_type").asString());
        HttpResponse<byte[]> svg = raw(HttpRequest.newBuilder(URI.create(url(w(workspace) + "/artifacts/" + diagram
                + "/download"))).GET());
        String svgText = new String(svg.body(), StandardCharsets.UTF_8);
        assertTrue(svgText.startsWith("<svg") || svgText.startsWith("<?xml"), svgText);
        assertFalse(svgText.contains("<script"));
        assertTrue(svgText.contains("&lt;b&gt;"));
        assertTrue(svg.headers().firstValue("Content-Disposition").orElseThrow().startsWith("attachment"));
    }

    @Test
    void privacyExportWorkspaceDeletionAndReauthentication() throws Exception {
        UUID account = accountId();
        jdbc.update("UPDATE privacy_request SET state = 'failed' WHERE account_id = ? AND state IN ('queued', "
                + "'running')", account);
        Response export = call("POST", "/api/v1/me/privacy-requests", "{\"kind\":\"export\"}");
        assertEquals(202, export.status(), export.raw().body());
        Response duplicate = call("POST", "/api/v1/me/privacy-requests", "{\"kind\":\"export\"}");
        assertEquals(409, duplicate.status());
        assertEquals("INVALID_STATE", duplicate.json().path(CODE).asString());
        Response badConfirmation = call("POST", "/api/v1/me/privacy-requests",
                "{\"kind\":\"account_deletion\",\"confirmation\":\"oui\"}");
        assertEquals(422, badConfirmation.status());

        String requestId = export.json().path("privacy_request_id").asString();
        UUID execution = UUID.fromString(export.json().path("execution_id").asString());
        assertEquals(409, call("GET", "/api/v1/me/privacy-requests/" + requestId + "/download", null).status());
        assertEquals("queued", jdbc.queryForObject("SELECT state FROM execution WHERE id = ? AND workspace_id IS NULL "
                + "AND kind = 'export'", String.class, execution));
        assertTrue(worker.run(execution));
        assertEquals("succeeded", jdbc.queryForObject("SELECT state FROM execution WHERE id = ?", String.class,
                execution));
        Response done = call("GET", "/api/v1/me/privacy-requests/" + requestId, null);
        assertEquals("succeeded", done.json().path("state").asString());
        assertTrue(done.json().path("capabilities").path("download").asBoolean());
        HttpResponse<byte[]> zip = raw(HttpRequest.newBuilder(URI.create(url("/api/v1/me/privacy-requests/"
                + requestId + "/download"))).GET());
        assertEquals(200, zip.statusCode());
        Set<String> entries = new HashSet<>();
        try (ZipInputStream stream = new ZipInputStream(new ByteArrayInputStream(zip.body()))) {
            for (ZipEntry entry = stream.getNextEntry(); entry != null; entry = stream.getNextEntry()) {
                entries.add(entry.getName());
            }
        }
        assertTrue(entries.contains("account.json"), entries.toString());
        assertTrue(entries.stream().anyMatch(name -> name.endsWith("/note.json")), entries.toString());
        assertEquals(1, call("GET", "/api/v1/me/privacy-requests", null).json().path("items").size());

        UUID workspace = freshWorkspace();
        String name = jdbc.queryForObject("SELECT name FROM workspace WHERE id = ?", String.class, workspace);
        assertEquals(422, call("POST", w(workspace) + "/privacy-requests",
                "{\"kind\":\"workspace_deletion\",\"confirmation\":\"autre\"}").status());
        Response deletion = call("POST", w(workspace) + "/privacy-requests",
                "{\"kind\":\"workspace_deletion\",\"confirmation\":\"" + name + "\"}");
        assertEquals(202, deletion.status(), deletion.raw().body());
        privacy.run(job(workspace, UUID.fromString(deletion.json().path("execution_id").asString()), "purge",
                "{\"privacy_request_id\":\"" + deletion.json().path("privacy_request_id").asString() + "\"}"));
        assertNotNull(jdbc.queryForObject("SELECT deleted_at FROM workspace WHERE id = ?", Object.class, workspace));

        MockHttpServletRequest stale = new MockHttpServletRequest();
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(SessionValidityFilter.LOGIN_TIME, System.currentTimeMillis() - 10 * 60 * 1000L);
        stale.setSession(session);
        ApiProblem problem = assertThrows(ApiProblem.class, () -> Reauth.require(stale));
        assertEquals("REAUTHENTICATION_REQUIRED", problem.code());
        Reauth.mark(stale);
        Reauth.require(stale);
    }

    private UUID execution(UUID workspace, String kind) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO execution (id, workspace_id, requested_by, kind, trigger, state) "
                + "VALUES (?, ?, ?, ?, 'quick_action', 'running')", id, workspace, accountId(), kind);
        return id;
    }

    private ExecutionHandler.Job job(UUID workspace, UUID execution, String kind, String input) {
        return new ExecutionHandler.Job(execution, workspace, workspace == null ? null : defaultProject(workspace),
                null, null, accountId(), kind, "manual", mapper.readTree(input), 1);
    }
}
