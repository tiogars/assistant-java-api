package fr.tiogars.domaintemplate.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import fr.tiogars.domaintemplate.api.content.Trash;
import tools.jackson.databind.JsonNode;

/** Identity (account, sessions, workspaces, members, consents) and content (projects, notes, trash, search). */
class IdentityContentApiTest extends ApiIntegrationTest {
    private static final String BLOCKS = "\"blocks\":[{\"id\":\"20000000-0000-4000-8000-000000000001\","
            + "\"type\":\"text\",\"text\":\"Comparer les trajets en train vers Lyon.\"}]";

    @Autowired
    private Trash trash;

    @Test
    void accountPreferencesSessionsAndReauthentication() throws Exception {
        Response me = call("GET", "/api/v1/me", null);
        assertEquals(200, me.status(), me.raw().body());
        assertEquals(USERNAME, me.json().get("username").asString());
        assertNotNull(me.json().get("csrf_token").asString());
        assertEquals(accountId().toString(), me.json().get("id").asString());
        assertTrue(me.json().get("workspaces").size() >= 1);
        assertNotNull(me.json().get("personal_workspace_id").asString(null));
        String etag = me.header("ETag");
        assertNotNull(etag);
        String displayName = me.json().get("display_name").asString();

        assertEquals(428, call("PATCH", "/api/v1/me", "{\"display_name\":\"Moi\"}").status());
        assertEquals(412, call("PATCH", "/api/v1/me", "{\"display_name\":\"Moi\"}", "\"999999\"").status());
        Response unknown = call("PATCH", "/api/v1/me", "{\"nickname\":\"x\"}", etag);
        assertEquals(422, unknown.status());
        assertEquals("UNKNOWN_FIELD", unknown.json().get("errors").get(0).get("code").asString());
        assertEquals(422, call("PATCH", "/api/v1/me", "{\"timezone\":\"Mars/Olympus\"}", etag).status());
        Response patched = call("PATCH", "/api/v1/me",
                "{\"display_name\":\"Testeur\",\"locale\":\"fr-FR\",\"timezone\":\"Europe/Paris\"}", etag);
        assertEquals(200, patched.status(), patched.raw().body());
        assertEquals("Testeur", patched.json().get("display_name").asString());
        assertEquals(USERNAME, patched.json().get("username").asString());
        assertNotNull(patched.json().get("csrf_token").asString());
        jdbc.update("UPDATE account SET display_name = ? WHERE id = ?", displayName, accountId());

        Response sessions = call("GET", "/api/v1/me/sessions", null);
        assertEquals(200, sessions.status(), sessions.raw().body());
        JsonNode current = null;
        for (JsonNode item : sessions.json().get("items")) {
            if (item.get("current").asBoolean()) {
                current = item;
            }
        }
        assertNotNull(current);
        assertEquals(64, current.get("id").asString().length());
        assertEquals(404, call("DELETE", "/api/v1/me/sessions/" + "0".repeat(64), null).status());
        assertEquals(200, call("GET", "/api/v1/me/security-settings", null).status());

        Response wrong = call("POST", "/api/v1/auth/reauthenticate", "{\"password\":\"nope\"}");
        assertEquals(403, wrong.status());
        assertEquals("INVALID_CREDENTIALS", wrong.code());
        Response reauth = call("POST", "/api/v1/auth/reauthenticate", "{\"password\":\"" + PASSWORD + "\"}");
        assertEquals(200, reauth.status(), reauth.raw().body());
        assertNotNull(reauth.json().get("valid_until").asString());

        assertEquals(204, call("DELETE", "/api/v1/me/sessions/" + current.get("id").asString(), null).status());
        assertEquals(401, call("GET", "/api/v1/me/sessions", null).status());
    }

    @Test
    void workspacesMembersInvitationsConsentsAndUsage() throws Exception {
        Response created = call("POST", "/api/v1/workspaces", "{\"name\":\"Société\"}");
        assertEquals(201, created.status(), created.raw().body());
        String w = w(UUID.fromString(created.json().get("id").asString()));
        assertEquals("owner", created.json().get("role").asString());
        assertEquals(422, call("POST", "/api/v1/workspaces", "{\"name\":\"X\",\"kind\":\"personal\"}").status());
        assertTrue(call("GET", "/api/v1/workspaces", null).json().get("items").size() >= 2);

        Response read = call("GET", w, null);
        assertEquals(200, read.status());
        Response renamed = call("PATCH", w, "{\"name\":\"Société 2\",\"ai_allowed\":true}", read.header("ETag"));
        assertEquals(200, renamed.status(), renamed.raw().body());
        assertTrue(renamed.json().get("ai_allowed").asBoolean());
        assertEquals(412, call("PATCH", w, "{\"name\":\"Encore\"}", read.header("ETag")).status());

        Response members = call("GET", w + "/members", null);
        assertEquals(200, members.status(), members.raw().body());
        assertEquals(1, members.json().get("items").size());
        Response lastOwner = call("PATCH", w + "/members/" + accountId(), "{\"role\":\"editor\"}");
        assertEquals(409, lastOwner.status());
        assertEquals("LAST_OWNER", lastOwner.code());
        Response invite = call("POST", w + "/invitations", "{\"email\":\"a@example.org\",\"role\":\"editor\"}");
        assertEquals(409, invite.status());
        assertEquals("INVALID_STATE", invite.code());

        Response outdated = call("POST", w + "/consents",
                "{\"purpose\":\"ai_processing\",\"policy_version\":\"1999-01\",\"granted\":true}");
        assertEquals(422, outdated.status());
        String policy = outdated.json().get("current_policy_version").asString();
        Response consent = call("POST", w + "/consents",
                "{\"purpose\":\"ai_processing\",\"policy_version\":\"" + policy + "\",\"granted\":true}");
        assertEquals(201, consent.status(), consent.raw().body());
        assertTrue(consent.json().get("valid").asBoolean());
        Response consents = call("GET", w + "/consents", null);
        assertEquals(2, consents.json().get("items").size());

        Response usage = call("GET", w + "/usage", null);
        assertEquals(200, usage.status(), usage.raw().body());

        UUID other = access.account("someone-else-" + UUID.randomUUID()).accountId();
        String foreign = w(access.createWorkspace(other, "company", "Étranger"));
        assertEquals(404, call("GET", foreign, null).status());
        assertEquals(404, call("GET", foreign + "/notes", null).status());
        assertEquals(404, call("POST", foreign + "/notes", "{\"title\":\"x\"}").status());
    }

    @Test
    void projectsNotesRevisionsAndArchive() throws Exception {
        UUID workspaceId = freshWorkspace();
        String w = w(workspaceId);
        Response project = call("POST", w + "/projects", "{\"name\":\"Voyage\",\"description\":\"Été\"}");
        assertEquals(201, project.status(), project.raw().body());
        String projectId = project.json().get("id").asString();
        Response unknown = call("POST", w + "/projects", "{\"name\":\"X\",\"color\":\"red\"}");
        assertEquals(422, unknown.status());
        assertEquals("UNKNOWN_FIELD", unknown.json().get("errors").get(0).get("code").asString());

        Response untitled = call("POST", w + "/notes", "{}");
        assertEquals(201, untitled.status(), untitled.raw().body());
        assertEquals("Sans titre", untitled.json().get("title").asString());
        assertEquals(defaultProject(workspaceId).toString(), untitled.json().get("project_id").asString());

        Response category = call("POST", w + "/categories", "{\"name\":\"Loisirs\",\"color\":\"#AABBCC\"}");
        assertEquals(201, category.status(), category.raw().body());
        assertEquals(422, call("POST", w + "/categories", "{\"name\":\"  LOISIRS \"}").status());
        Response tag = call("POST", w + "/tags", "{\"name\":\"train\"}");
        assertEquals(201, tag.status());
        String categoryId = category.json().get("id").asString();
        String tagId = tag.json().get("id").asString();

        Response note = call("POST", w + "/notes", "{\"project_id\":\"" + projectId + "\",\"title\":\"Séjour\","
                + "\"category_id\":\"" + categoryId + "\",\"tag_ids\":[\"" + tagId + "\"]," + BLOCKS + "}");
        assertEquals(201, note.status(), note.raw().body());
        String n = w + "/notes/" + note.json().get("id").asString();
        assertEquals(428, call("PATCH", n, "{\"title\":\"Nouveau\"}").status());
        Response edited = call("PATCH", n, "{\"title\":\"Séjour à Lyon\"}", "\"1\"");
        assertEquals(200, edited.status(), edited.raw().body());
        assertEquals(2, edited.json().get("version").asLong());
        assertEquals(412, call("PATCH", n, "{\"title\":\"Vieux\"}", "\"1\"").status());

        Response list = call("GET", w + "/notes?tag_id=" + tagId, null);
        assertEquals(1, list.json().get("items").size());
        assertEquals(1, call("GET", w + "/notes?uncategorized=true", null).json().get("items").size());
        Response revisions = call("GET", n + "/revisions", null);
        assertEquals(2, revisions.json().get("items").size());
        assertEquals("Séjour", call("GET", n + "/revisions/1", null).json().get("title").asString());

        assertEquals(204, call("DELETE", w + "/tags/" + tagId, null).status());
        Response afterTag = call("GET", n, null);
        assertEquals(0, afterTag.json().get("tag_ids").size());
        assertEquals(3, afterTag.json().get("version").asLong());
        Response missing = call("POST", n + "/restore-revision", "{\"revision_no\":1}", "\"3\"");
        assertEquals(409, missing.status(), missing.raw().body());
        assertEquals("MISSING_CLASSIFICATION", missing.json().get("reason").asString());
        assertEquals(tagId, missing.json().get("missing_tag_ids").get(0).asString());
        Response restored = call("POST", n + "/restore-revision",
                "{\"revision_no\":1,\"allow_missing_classification\":true}", "\"3\"");
        assertEquals(200, restored.status(), restored.raw().body());
        assertEquals("Séjour", restored.json().get("title").asString());
        assertEquals(4, restored.json().get("version").asLong());

        String p = w + "/projects/" + projectId;
        Response archived = call("PATCH", p, "{\"archived\":true}", "\"1\"");
        assertEquals(200, archived.status(), archived.raw().body());
        assertTrue(archived.json().get("archived").asBoolean());
        Response refused = call("POST", w + "/notes", "{\"project_id\":\"" + projectId + "\"}");
        assertEquals(409, refused.status());
        assertEquals("PROJECT_ARCHIVED", refused.code());
        assertEquals(409, call("PATCH", n, "{\"title\":\"x\"}", "\"4\"").status());
        assertEquals(204, call("DELETE", w + "/categories/" + categoryId, null).status());
        assertTrue(call("GET", n, null).json().get("category_id").isNull());
        assertEquals(1, call("GET", w + "/projects?archived=true", null).json().get("items").size());

        String defaultP = w + "/projects/" + defaultProject(workspaceId);
        Response defaultArchive = call("PATCH", defaultP, "{\"archived\":true}", "\"1\"");
        assertEquals(409, defaultArchive.status());
        assertEquals(409, call("DELETE", defaultP, null).status());
    }

    @Test
    void trashAndSearch() throws Exception {
        UUID workspaceId = freshWorkspace();
        String w = w(workspaceId);
        String projectId = call("POST", w + "/projects", "{\"name\":\"Lecture\"}").json().get("id").asString();
        Response note = call("POST", w + "/notes", "{\"project_id\":\"" + projectId + "\",\"title\":\"Roman\","
                + BLOCKS + "}");
        String noteId = note.json().get("id").asString();
        Response other = call("POST", w + "/notes", "{\"title\":\"Courses\"}");
        String otherId = other.json().get("id").asString();

        Response found = call("GET", w + "/search?q=trajets%20Lyon", null);
        assertEquals(200, found.status(), found.raw().body());
        assertEquals(1, found.json().get("items").size());
        assertEquals("note", found.json().get("items").get(0).get("type").asString());
        assertTrue(found.json().get("items").get(0).get("excerpt").asString().contains("«"));
        assertEquals(422, call("GET", w + "/search?q=a", null).status());

        assertEquals(204, call("DELETE", w + "/notes/" + otherId, null).status());
        assertEquals(404, call("GET", w + "/notes/" + otherId, null).status());
        UUID queued = UUID.randomUUID();
        UUID running = UUID.randomUUID();
        for (UUID execution : new UUID[] {queued, running}) {
            jdbc.update("INSERT INTO execution (id, workspace_id, project_id, requested_by, kind, trigger, state) "
                    + "VALUES (?, ?, ?, ?, 'ai_summary', 'manual', ?)", execution, workspaceId,
                    UUID.fromString(projectId), accountId(), execution.equals(queued) ? "queued" : "running");
        }
        assertEquals(204, call("DELETE", w + "/projects/" + projectId, null).status());
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM execution WHERE id IN (?, ?) "
                + "AND cancel_requested_at IS NOT NULL", Integer.class, queued, running));
        assertEquals(0, call("GET", w + "/search?q=trajets", null).json().get("items").size());
        Response bin = call("GET", w + "/trash", null);
        assertEquals(200, bin.status(), bin.raw().body());
        assertEquals(2, bin.json().get("items").size());
        assertEquals(1, call("GET", w + "/trash?type=projects", null).json().get("items").size());

        Response orphan = call("POST", w + "/trash/notes/" + noteId + "/restore", null);
        assertEquals(409, orphan.status());
        assertEquals(200, call("POST", w + "/trash/projects/" + projectId + "/restore", null).status());
        assertEquals(200, call("GET", w + "/notes/" + noteId, null).status());
        assertEquals(200, call("POST", w + "/trash/notes/" + otherId + "/restore", null).status());
        assertEquals(0, call("GET", w + "/trash", null).json().get("items").size());

        call("DELETE", w + "/notes/" + otherId, null);
        jdbc.update("UPDATE note SET deleted_at = now() - interval '31 days' WHERE id = ?", UUID.fromString(otherId));
        assertTrue(trash.purgeExpired() >= 1);
        assertNull(jdbc.queryForList("SELECT id FROM note WHERE id = ?", UUID.fromString(otherId)).stream()
                .findFirst().orElse(null));
        assertFalse(call("GET", w + "/search?q=trajets", null).json().get("items").isEmpty());
    }
}
