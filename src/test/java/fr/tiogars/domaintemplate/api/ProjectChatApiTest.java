package fr.tiogars.domaintemplate.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import fr.tiogars.domaintemplate.api.conversation.ChatDocuments;
import fr.tiogars.domaintemplate.api.conversation.ChatScope;
import fr.tiogars.domaintemplate.api.conversation.ChatTools;
import fr.tiogars.domaintemplate.api.conversation.Messages;
import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import fr.tiogars.domaintemplate.api.execution.ExecutionHandler;
import fr.tiogars.domaintemplate.api.proposals.ChatProposals;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import tools.jackson.databind.JsonNode;

class ProjectChatApiTest extends ApiIntegrationTest {
    @Autowired private ChatScope scopes;
    @Autowired private ChatDocuments documents;
    @Autowired private Messages messages;
    @Autowired private ChatProposals proposals;
    @Autowired private ChatTools tools;

    private UUID conversation(UUID workspace) throws Exception {
        return UUID.fromString(call("POST", w(workspace) + "/conversations", "{}").json().path("id").asString());
    }

    private UUID note(UUID workspace, UUID project, String title) throws Exception {
        Response response = call("POST", w(workspace) + "/notes", mapper.writeValueAsString(Map.of(
                "project_id", project, "title", title, "blocks", List.of(Map.of(
                        "id", UUID.randomUUID(), "type", "text", "text", "Texte " + title)))));
        assertEquals(201, response.status(), response.raw().body());
        return UUID.fromString(response.json().path("id").asString());
    }

    private UUID project(UUID workspace) throws Exception {
        return UUID.fromString(call("POST", w(workspace) + "/projects", "{\"name\":\"Autre\"}")
                .json().path("id").asString());
    }

    @Test
    void selectionIsServerScopedAndRemovingAProjectResetsModelHistory() throws Exception {
        UUID workspace = freshWorkspace();
        UUID main = defaultProject(workspace);
        UUID other = project(workspace);
        UUID conversation = conversation(workspace);
        note(workspace, main, "Principal");
        UUID hidden = note(workspace, other, "SENTINELLE");
        ChatScope.Scope initial = scopes.require(workspace, conversation, accountId(), 1L);
        assertEquals(1, ((List<?>) documents.search(initial, "note", "", 0).get("items")).size());
        assertThrows(ApiProblem.class, () -> documents.read(initial, "note", hidden, 0));
        Response selected = call("PATCH", w(workspace) + "/conversations/" + conversation,
                "{\"context_project_ids\":[\"" + other + "\"]}", "\"1\"");
        assertEquals(200, selected.status(), selected.raw().body());
        assertEquals(2, selected.json().path("context_version").asLong());
        ChatScope.Scope expanded = scopes.require(workspace, conversation, accountId(), 2L);
        assertEquals("SENTINELLE", documents.read(expanded, "note", hidden, 0).get("title"));
        UUID msg = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO message (id,workspace_id,conversation_id,sequence_no,role,text,status,context_version,
                  context_project_ids) VALUES (?,?,?,1,'assistant','SENTINELLE','completed',2,ARRAY[?::uuid,?::uuid])
                """, msg, workspace, conversation, main, other);
        assertEquals(1, messages.history(conversation, 5, 20).size());
        Response removed = call("PATCH", w(workspace) + "/conversations/" + conversation,
                "{\"context_project_ids\":[]}", "\"2\"");
        assertEquals(200, removed.status(), removed.raw().body());
        assertTrue(messages.history(conversation, 5, 20).isEmpty());
        assertThrows(ExecutionFailure.class, () -> scopes.require(workspace, conversation, accountId(), 2L));
        assertTrue(((List<?>) documents.search(scopes.require(workspace, conversation, accountId(), 3L),
                "message", "SENTINELLE", 0).get("items")).isEmpty());
        UUID foreign = defaultProject(freshWorkspace());
        assertEquals(422, call("PATCH", w(workspace) + "/conversations/" + conversation,
                "{\"context_project_ids\":[\"" + foreign + "\"]}", "\"3\"").status());
    }

    private ExecutionHandler.Job job(UUID workspace, UUID conversation) {
        UUID message = UUID.randomUUID();
        UUID execution = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO message (id,workspace_id,conversation_id,sequence_no,role,text,status)
                VALUES (?,?,?,1,'user','Modifier ma note','completed')""", message, workspace, conversation);
        jdbc.update("""
                INSERT INTO execution (id,workspace_id,project_id,source_message_id,requested_by,kind,trigger,state)
                VALUES (?,?,?,?,?,'chat','manual','succeeded')""",
                execution, workspace, defaultProject(workspace), message, accountId());
        return new ExecutionHandler.Job(execution, workspace, defaultProject(workspace), null, message,
                accountId(), "chat", "manual", mapper.createObjectNode(), 1);
    }

    @Test
    void mutationsAreOnlyProposalsUntilExplicitAcceptanceAndVersionConflictsNeverOverwrite() throws Exception {
        UUID workspace = freshWorkspace();
        UUID conversation = conversation(workspace);
        UUID note = note(workspace, defaultProject(workspace), "Avant");
        ExecutionHandler.Job job = job(workspace, conversation);
        ChatScope.Scope scope = scopes.require(workspace, conversation, accountId(), 1L);
        JsonNode request = mapper.valueToTree(Map.of("operation", "update_note", "project_id", scope.projects().getFirst(),
                "target_id", note, "base_version", 1, "patch", Map.of("title", "Après"), "rationale", "Demandé"));
        UUID proposal = (UUID) proposals.stage(job, scope, request).get("proposal_id");
        assertEquals("Avant", jdbc.queryForObject("SELECT title FROM note WHERE id = ?", String.class, note));
        boolean bodyPreserved = false;
        for (JsonNode line : call("GET", w(workspace) + "/proposals/" + proposal, null).json().path("diff")) {
            if ("Texte Avant".equals(line.path("text").asString())) {
                assertEquals("equal", line.path("op").asString());
                bodyPreserved = true;
            }
        }
        assertTrue(bodyPreserved, "A title-only proposal must not preview deletion of the note body");
        Response accepted = call("POST", w(workspace) + "/proposals/" + proposal + "/accept",
                "{\"expected_target_version\":1}");
        assertEquals(200, accepted.status(), accepted.raw().body());
        assertEquals("Après", jdbc.queryForObject("SELECT title FROM note WHERE id = ?", String.class, note));
        assertEquals(200, call("POST", w(workspace) + "/proposals/" + proposal + "/accept",
                "{\"expected_target_version\":1}").status());
        assertEquals(2L, jdbc.queryForObject("SELECT version FROM note WHERE id = ?", Long.class, note));

        JsonNode stale = mapper.valueToTree(Map.of("operation", "update_note", "project_id", scope.projects().getFirst(),
                "target_id", note, "base_version", 2, "patch", Map.of("title", "Obsolète"), "rationale", "Demandé"));
        UUID pending = (UUID) proposals.stage(job, scope, stale).get("proposal_id");
        jdbc.update("UPDATE note SET version = version + 1 WHERE id = ?", note);
        assertEquals(409, call("POST", w(workspace) + "/proposals/" + pending + "/accept",
                "{\"expected_target_version\":2}").status());
        assertEquals("Après", jdbc.queryForObject("SELECT title FROM note WHERE id = ?", String.class, note));
    }

    @Test
    void taskAndTrashProposalsHaveNoSideEffectsBeforeConfirmation() throws Exception {
        UUID workspace = freshWorkspace();
        UUID conversation = conversation(workspace);
        ExecutionHandler.Job job = job(workspace, conversation);
        ChatScope.Scope scope = scopes.require(workspace, conversation, accountId(), 1L);
        JsonNode task = mapper.valueToTree(Map.of("operation", "create_task", "project_id", scope.projects().getFirst(),
                "patch", Map.of("name", "Rappel", "kind", "manual_reminder", "enabled", false), "rationale", "Demandé"));
        UUID proposal = (UUID) proposals.stage(job, scope, task).get("proposal_id");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM task WHERE workspace_id = ?", Integer.class, workspace));
        Response accepted = call("POST", w(workspace) + "/proposals/" + proposal + "/accept", "{}");
        assertEquals(200, accepted.status(), accepted.raw().body());
        UUID taskId = UUID.fromString(accepted.json().path("task_id").asString());
        assertEquals(false, jdbc.queryForObject("SELECT enabled FROM task WHERE id = ?", Boolean.class, taskId));
        JsonNode update = mapper.valueToTree(Map.of("operation", "update_task", "project_id", scope.projects().getFirst(),
                "target_id", taskId, "base_version", 1, "patch", Map.of("name", "Nouveau rappel"), "rationale", "Demandé"));
        UUID updateId = (UUID) proposals.stage(job, scope, update).get("proposal_id");
        assertEquals(200, call("POST", w(workspace) + "/proposals/" + updateId + "/accept",
                "{\"expected_target_version\":1}").status());

        UUID note = note(workspace, scope.projects().getFirst(), "À garder");
        JsonNode trash = mapper.valueToTree(Map.of("operation", "trash_note", "project_id", scope.projects().getFirst(),
                "target_id", note, "base_version", 1, "patch", Map.of(), "rationale", "Demandé"));
        UUID trashId = (UUID) proposals.stage(job, scope, trash).get("proposal_id");
        assertEquals(200, call("POST", w(workspace) + "/proposals/" + trashId + "/accept",
                "{\"expected_target_version\":1}").status());
        assertEquals(true, jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM note WHERE id = ?", Boolean.class, note));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM execution WHERE task_id = ?", Integer.class, taskId));
    }

    @Test
    void pdfReadsRequireALiveProjectAssociationAndReturnTheActualPage() throws Exception {
        UUID workspace = freshWorkspace();
        UUID conversation = conversation(workspace);
        UUID project = defaultProject(workspace);
        UUID note = note(workspace, project, "Document");
        UUID file = UUID.randomUUID();
        byte[] bytes;
        try (PDDocument pdf = new PDDocument(); var output = new java.io.ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(50, 700);
                content.showText("Contrat SENTINELLEPDF");
                content.endText();
            }
            pdf.save(output);
            bytes = output.toByteArray();
        }
        jdbc.update("""
                INSERT INTO file (id,workspace_id,account_id,name,media_type,size_bytes,purpose,state,sha256)
                VALUES (?,?,?,'contrat.pdf','application/pdf',?,'attachment','clean',?)""",
                file, workspace, accountId(), bytes.length, "a".repeat(64));
        jdbc.update("INSERT INTO file_content (file_id,content) VALUES (?,?)", file, bytes);
        ChatScope.Scope scope = scopes.require(workspace, conversation, accountId(), 1L);
        assertThrows(ApiProblem.class, () -> documents.read(scope, "pdf", file, 1));
        jdbc.update("INSERT INTO note_file (workspace_id,note_id,file_id) VALUES (?,?,?)", workspace, note, file);
        Map<String, Object> page = documents.read(scope, "pdf", file, 1);
        assertEquals(1, page.get("page"));
        assertTrue(page.get("text").toString().contains("SENTINELLEPDF"));
        assertEquals(1, ((List<?>) documents.search(scope, "pdf", "SENTINELLEPDF", 0).get("items")).size());
        jdbc.update("UPDATE note SET deleted_at = now() WHERE id = ?", note);
        assertThrows(ApiProblem.class, () -> documents.read(scope, "pdf", file, 1));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void emptyAndEncryptedPdfsHaveExplicitErrorsAndNoIndexedContent(boolean encrypted) throws Exception {
        UUID workspace = freshWorkspace();
        UUID conversation = conversation(workspace);
        UUID note = note(workspace, defaultProject(workspace), "Pièce jointe");
        UUID file = UUID.randomUUID();
        byte[] bytes;
        try (PDDocument pdf = new PDDocument(); var output = new java.io.ByteArrayOutputStream()) {
            pdf.addPage(new PDPage());
            if (encrypted) {
                pdf.protect(new org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy(
                        "owner-test", "reader-test", new org.apache.pdfbox.pdmodel.encryption.AccessPermission()));
            }
            pdf.save(output);
            bytes = output.toByteArray();
        }
        jdbc.update("""
                INSERT INTO file (id,workspace_id,account_id,name,media_type,size_bytes,purpose,state,sha256)
                VALUES (?,?,?,'document.pdf','application/pdf',?,'attachment','clean',?)""",
                file, workspace, accountId(), bytes.length, "b".repeat(64));
        jdbc.update("INSERT INTO file_content (file_id,content) VALUES (?,?)", file, bytes);
        jdbc.update("INSERT INTO note_file (workspace_id,note_id,file_id) VALUES (?,?,?)", workspace, note, file);
        ChatScope.Scope scope = scopes.require(workspace, conversation, accountId(), 1L);
        String code = encrypted ? "PDF_ENCRYPTED" : "PDF_NO_TEXT";
        assertEquals(code, assertThrows(ExecutionFailure.class, () -> documents.read(scope, "pdf", file, 1)).code());
        assertEquals(code, jdbc.queryForObject("SELECT pdf_index_error FROM file WHERE id = ?", String.class, file));
        assertEquals("failed", jdbc.queryForObject("SELECT pdf_index_state FROM file WHERE id = ?", String.class, file));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM pdf_text_page WHERE file_id = ?", Integer.class, file));
    }

    @Test
    void largeNotesAreReadInBoundedExcerptsAndCannotBeReplacedFromIncompleteBlocks() throws Exception {
        UUID workspace = freshWorkspace();
        UUID conversation = conversation(workspace);
        Response created = call("POST", w(workspace) + "/notes", mapper.writeValueAsString(Map.of(
                "title", "Document long", "blocks", List.of(Map.of(
                        "id", UUID.randomUUID(), "type", "text", "text", "a".repeat(7000))))));
        assertEquals(201, created.status(), created.raw().body());
        UUID note = UUID.fromString(created.json().path("id").asString());
        ChatScope.Scope scope = scopes.require(workspace, conversation, accountId(), 1L);
        var session = tools.open(job(workspace, conversation), scope, () -> {});
        var read = session.tools().get(1);
        var propose = session.tools().get(2);
        var request = mapper.valueToTree(Map.of("operation", "update_note", "project_id", scope.projects().getFirst(),
                "target_id", note, "base_version", 1, "patch", Map.of("blocks", List.of()), "rationale", "Demandé"));
        JsonNode unread = mapper.readTree(propose.call(request.toString())).path("error");
        assertEquals("VALIDATION_FAILED", unread.path("code").asString());
        assertTrue(unread.path("message").asString().contains("Lire la cible"));
        JsonNode source = mapper.readTree(read.call(
                "{\"type\":\"note\",\"id\":\"" + note + "\",\"offset\":0}"));
        assertEquals(6000, source.path("text").asString().length());
        assertEquals(6000, source.path("next_offset").asInt());
        assertFalse(source.path("blocks_complete").asBoolean());
        assertFalse(source.has("blocks"));
        JsonNode incomplete = mapper.readTree(propose.call(request.toString())).path("error");
        assertEquals("VALIDATION_FAILED", incomplete.path("code").asString());
        assertTrue(incomplete.path("message").asString().contains("Blocs trop volumineux"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM proposal WHERE workspace_id = ?", Integer.class, workspace));
        assertEquals(1L, jdbc.queryForObject("SELECT version FROM note WHERE id = ?", Long.class, note));
    }

    @Test
    void failedGenerationsCannotOfferAnApplicableMutation() throws Exception {
        UUID workspace = freshWorkspace();
        UUID conversation = conversation(workspace);
        ExecutionHandler.Job job = job(workspace, conversation);
        ChatScope.Scope scope = scopes.require(workspace, conversation, accountId(), 1L);
        JsonNode create = mapper.valueToTree(Map.of("operation", "create_note", "project_id", scope.projects().getFirst(),
                "patch", Map.of("title", "Non appliquée", "blocks", List.of()), "rationale", "Demandé"));
        UUID proposal = (UUID) proposals.stage(job, scope, create).get("proposal_id");
        jdbc.update("UPDATE execution SET state = 'failed' WHERE id = ?", job.id());
        assertFalse(call("GET", w(workspace) + "/proposals/" + proposal, null)
                .json().path("capabilities").path("accept").asBoolean());
        assertEquals(404, call("POST", w(workspace) + "/proposals/" + proposal + "/accept", "{}").status());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM note WHERE workspace_id = ?", Integer.class, workspace));
    }

    @Test
    void theFiveAdditionalProjectsLimitIsEnforcedByTheApi() throws Exception {
        UUID workspace = freshWorkspace();
        UUID conversation = conversation(workspace);
        var selected = new java.util.ArrayList<UUID>();
        for (int index = 0; index < 5; index++) {
            selected.add(project(workspace));
        }
        assertEquals(200, call("PATCH", w(workspace) + "/conversations/" + conversation,
                mapper.writeValueAsString(Map.of("context_project_ids", selected)), "\"1\"").status());
        selected.add(project(workspace));
        assertEquals(422, call("PATCH", w(workspace) + "/conversations/" + conversation,
                mapper.writeValueAsString(Map.of("context_project_ids", selected)), "\"2\"").status());
        assertEquals(6, scopes.require(workspace, conversation, accountId(), 2L).projects().size());
        jdbc.update("DELETE FROM membership WHERE workspace_id = ? AND account_id = ?", workspace, accountId());
        ExecutionFailure revoked = assertThrows(ExecutionFailure.class,
                () -> scopes.require(workspace, conversation, accountId(), 2L));
        assertEquals("INSUFFICIENT_ROLE", revoked.code());
    }

    @Test
    void aRejectedCreationAndAProposalFromAnOldContextCannotWrite() throws Exception {
        UUID workspace = freshWorkspace();
        UUID conversation = conversation(workspace);
        ExecutionHandler.Job job = job(workspace, conversation);
        ChatScope.Scope scope = scopes.require(workspace, conversation, accountId(), 1L);
        JsonNode create = mapper.valueToTree(Map.of("operation", "create_note", "project_id", scope.projects().getFirst(),
                "patch", Map.of("title", "Proposée", "blocks", List.of()), "rationale", "Demandé"));
        UUID rejected = (UUID) proposals.stage(job, scope, create).get("proposal_id");
        assertEquals(200, call("POST", w(workspace) + "/proposals/" + rejected + "/reject", "{}").status());
        assertEquals(409, call("POST", w(workspace) + "/proposals/" + rejected + "/accept", "{}").status());
        UUID stale = (UUID) proposals.stage(job, scope, create).get("proposal_id");
        UUID another = project(workspace);
        assertEquals(200, call("PATCH", w(workspace) + "/conversations/" + conversation,
                "{\"context_project_ids\":[\"" + another + "\"]}", "\"1\"").status());
        assertEquals(409, call("POST", w(workspace) + "/proposals/" + stale + "/accept", "{}").status());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM note WHERE workspace_id = ?", Integer.class, workspace));
    }

    @Test
    void anAddedProjectAcceptsConfirmedWritesButAnUnselectedOneDoesNot() throws Exception {
        UUID workspace = freshWorkspace();
        UUID conversation = conversation(workspace);
        UUID added = project(workspace);
        UUID unselected = project(workspace);
        ExecutionHandler.Job job = job(workspace, conversation);
        JsonNode outside = mapper.valueToTree(Map.of("operation", "create_note", "project_id", unselected,
                "patch", Map.of("title", "Hors périmètre", "blocks", List.of()), "rationale", "Demandé"));
        assertThrows(ApiProblem.class,
                () -> proposals.stage(job, scopes.require(workspace, conversation, accountId(), 1L), outside));
        assertEquals(200, call("PATCH", w(workspace) + "/conversations/" + conversation,
                "{\"context_project_ids\":[\"" + added + "\"]}", "\"1\"").status());
        ChatScope.Scope scope = scopes.require(workspace, conversation, accountId(), 2L);
        JsonNode create = mapper.valueToTree(Map.of("operation", "create_note", "project_id", added,
                "patch", Map.of("title", "Projet ajouté", "blocks", List.of()), "rationale", "Demandé"));
        UUID proposal = (UUID) proposals.stage(job, scope, create).get("proposal_id");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM note WHERE project_id = ?", Integer.class, added));
        Response accepted = call("POST", w(workspace) + "/proposals/" + proposal + "/accept", "{}");
        assertEquals(200, accepted.status(), accepted.raw().body());
        assertEquals("Projet ajouté",
                jdbc.queryForObject("SELECT title FROM note WHERE project_id = ?", String.class, added));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM note WHERE project_id = ?", Integer.class, unselected));
    }
}
