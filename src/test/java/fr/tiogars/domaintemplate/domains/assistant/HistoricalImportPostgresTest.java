package fr.tiogars.domaintemplate.domains.assistant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import fr.tiogars.domaintemplate.api.ApiIntegrationTest;

class HistoricalImportPostgresTest extends ApiIntegrationTest {
    @Test
    void explicitVersionedImportIsAtomicFaithfulSuspendedDurableAndOneWay() throws Exception {
        UUID personal = freshWorkspace();
        UUID company = freshWorkspace();
        var initial = AssistantState.initial();
        var revision = new AssistantState.Revision(1, "Version historique",
                List.of(new AssistantState.Block("item", "checklist", "Fait", true)),
                "retired-category", List.of("retired-tag"), "2025-01-01T00:00:00Z");
        var note = new AssistantState.Note("note", "personnel", "personnel-default", true, 2, "Corbeille",
                List.of(new AssistantState.Block("link", "link", "https://example.invalid/source.pdf", null)),
                "", List.of(), "2025-01-02T00:00:00Z", List.of(revision));
        var task = new AssistantState.Task("task", "societe", "societe-default", "Suspendue", "Instructions",
                "weekly", "09:30", "0", "Europe/Paris", false);
        var discussion = new AssistantState.Discussion("discussion", "personnel", "personnel-default",
                "Préparation", "Sujet", List.of(new AssistantState.Message("message", "Ne pas envoyer au modèle", "2025-01-01T00:00:00Z")));
        var projects = List.of(initial.projects().getFirst(),
                new AssistantState.Project("societe-default", "societe", "Archive", "", true, true));
        var source = new AssistantState(initial.profile(), projects, List.of(note), List.of(), List.of(discussion), List.of(task));
        jdbc.update("INSERT INTO public.assistant_state (id, version, payload) VALUES (?, 4, CAST(? AS jsonb)) "
                + "ON CONFLICT (id) DO UPDATE SET version = 4, payload = EXCLUDED.payload",
                AssistantStateEntity.ACCOUNT_ID, mapper.writeValueAsString(source));
        String selection = mapper.writeValueAsString(Map.of("targets", Map.of("personnel", personal, "societe", company)));
        assertEquals(404, call("POST", "/api/v1/assistant/imports/preview",
                mapper.writeValueAsString(Map.of("targets", Map.of("personnel", personal, "societe", UUID.randomUUID())))).status());
        var preview = call("POST", "/api/v1/assistant/imports/preview", selection);
        assertEquals(200, preview.status(), preview.raw().body());
        assertTrue(preview.json().get("issues").isEmpty(), preview.raw().body());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM historical_mapping", Integer.class));
        String id = preview.json().get("id").asString();
        String confirmation = mapper.writeValueAsString(Map.of("confirmed", true, "sourceVersion", 4,
                "sourceHash", preview.json().get("sourceHash").asString()));
        jdbc.update("UPDATE public.assistant_state SET version = 5");
        assertEquals(409, call("POST", "/api/v1/assistant/imports/" + id + "/confirm", confirmation).status());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM historical_mapping", Integer.class));
        preview = call("POST", "/api/v1/assistant/imports/preview", selection);
        id = preview.json().get("id").asString();
        confirmation = mapper.writeValueAsString(Map.of("confirmed", true, "sourceVersion", 5,
                "sourceHash", preview.json().get("sourceHash").asString()));
        String route = "/api/v1/assistant/imports/" + id + "/confirm";
        assertEquals(409, call("POST", route, confirmation.replace("true", "false")).status());
        int projectsBefore = jdbc.queryForObject("SELECT count(*) FROM project WHERE workspace_id IN (?, ?)",
                Integer.class, personal, company);
        jdbc.execute("""
                CREATE FUNCTION assistant.reject_import_note() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'Synthetic transaction failure'; END; $$;
                CREATE TRIGGER reject_import_note BEFORE INSERT ON assistant.note FOR EACH ROW
                    EXECUTE FUNCTION assistant.reject_import_note()
                """);
        assertEquals(500, call("POST", route, confirmation).status());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM historical_mapping", Integer.class));
        assertEquals(projectsBefore, jdbc.queryForObject("SELECT count(*) FROM project WHERE workspace_id IN (?, ?)",
                Integer.class, personal, company));
        jdbc.execute("DROP TRIGGER reject_import_note ON assistant.note; DROP FUNCTION assistant.reject_import_note()");
        var imported = call("POST", route, confirmation);
        assertEquals(200, imported.status(), imported.raw().body());
        int mappings = jdbc.queryForObject("SELECT count(*) FROM historical_mapping", Integer.class);
        assertTrue(mappings >= 7);
        assertEquals(200, call("POST", route, confirmation).status());
        assertEquals(mappings, jdbc.queryForObject("SELECT count(*) FROM historical_mapping", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM task WHERE workspace_id = ? AND "
                + "(enabled OR next_run_at IS NOT NULL)", Integer.class, company));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM execution WHERE workspace_id IN (?, ?)",
                Integer.class, personal, company));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM conversation WHERE workspace_id = ?", Integer.class, personal));
        assertFalse(call("GET", w(personal) + "/historical-preparations", null).json().isEmpty());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM note WHERE workspace_id = ? AND deleted_at IS NOT NULL",
                Integer.class, personal));
        UUID importedNote = jdbc.queryForObject("SELECT resource_id FROM historical_mapping WHERE import_id = ? "
                + "AND kind = 'note' AND legacy_id = 'note'", UUID.class, UUID.fromString(id));
        var snapshot = call("GET", w(personal) + "/trash/notes/" + importedNote + "/snapshot", null);
        assertEquals(200, snapshot.status(), snapshot.raw().body());
        assertEquals("https://example.invalid/source.pdf", snapshot.json().get("blocks").get(0).get("url").asString());
        assertEquals(2, snapshot.json().get("version").asInt());
        var revisions = call("GET", w(personal) + "/trash/notes/" + importedNote + "/revisions?limit=1", null);
        assertEquals(200, revisions.status(), revisions.raw().body());
        assertEquals(1, revisions.json().get("items").size());
        assertEquals(404, call("GET", w(company) + "/trash/notes/" + importedNote + "/snapshot", null).status());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM note_revision WHERE workspace_id = ? "
                + "AND category_id_snapshot IS NOT NULL AND cardinality(tag_ids_snapshot) = 1", Integer.class, personal));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM project WHERE workspace_id = ? AND archived_at IS NOT NULL",
                Integer.class, company));
        var retained = call("GET", "/api/v1/assistant/state", null);
        assertEquals(mapper.valueToTree(source), retained.json().get("state"));
        assertEquals(409, call("PUT", "/api/v1/assistant/state", mapper.writeValueAsString(source), "\"5\"").status());
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> jdbc.update("UPDATE public.assistant_state SET version = 100"));
        UUID importedProject = jdbc.queryForObject("SELECT resource_id FROM historical_mapping WHERE import_id = ? "
                + "AND kind = 'project' AND legacy_id = 'personnel-default'", UUID.class, UUID.fromString(id));
        jdbc.update("DELETE FROM project WHERE id = ?", importedProject);
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM historical_preparation WHERE workspace_id = ?",
                Integer.class, personal));
        assertEquals(mappings, jdbc.queryForObject("SELECT count(*) FROM historical_mapping", Integer.class));
    }
}
