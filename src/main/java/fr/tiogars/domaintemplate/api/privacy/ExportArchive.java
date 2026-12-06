package fr.tiogars.domaintemplate.api.privacy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Builds the private ZIP of a privacy export. Rows are serialized by PostgreSQL ({@code to_jsonb}) so that
 * every column keeps its native JSON shape; secrets (upload token hashes) and binary columns are excluded.
 */
@Component
public class ExportArchive {
    /** Workspace tables exported in full, keyed by file name. */
    static final List<String> WORKSPACE_TABLES = List.of("project", "category", "tag", "note", "note_tag",
            "note_revision", "conversation", "message", "message_file", "note_file", "task", "proposal",
            "artifact", "transcription");
    private static final String ARRAY = "SELECT COALESCE(jsonb_agg(row_json), '[]'::jsonb)::text FROM (";
    private static final String JSON = ".json";

    private final JdbcClient jdbc;

    public ExportArchive(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Personal export: account, consents, memberships, personal workspace and references of contributions. */
    public byte[] account(UUID accountId) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            text(zip, "LISEZMOI.txt", """
                    Export personnel : données du compte, de l'espace personnel et références de vos contributions
                    dans les espaces partagés (sans copie de ces espaces).
                    """);
            text(zip, "account.json", rows("SELECT to_jsonb(a) AS row_json FROM account a WHERE a.id = :a", accountId));
            text(zip, "consents.json", rows("SELECT to_jsonb(c) AS row_json FROM consent c WHERE c.account_id = :a "
                    + "ORDER BY c.created_at", accountId));
            text(zip, "memberships.json", rows("""
                    SELECT jsonb_build_object('workspace_id', m.workspace_id, 'workspace_name', w.name,
                        'workspace_kind', w.kind, 'role', m.role, 'state', m.state, 'created_at', m.created_at)
                        AS row_json
                    FROM membership m JOIN workspace w ON w.id = m.workspace_id WHERE m.account_id = :a""", accountId));
            text(zip, "contributions.json", rows("""
                    SELECT jsonb_build_object('type', 'note', 'id', n.id, 'workspace_id', n.workspace_id,
                        'title', n.title, 'created_at', n.created_at) AS row_json
                    FROM note n JOIN workspace w ON w.id = n.workspace_id
                    WHERE n.created_by = :a AND w.kind = 'company' AND n.deleted_at IS NULL
                    UNION ALL
                    SELECT jsonb_build_object('type', 'message', 'id', m.id, 'workspace_id', m.workspace_id,
                        'conversation_id', m.conversation_id, 'created_at', m.created_at)
                    FROM message m JOIN workspace w ON w.id = m.workspace_id
                    WHERE m.created_by = :a AND w.kind = 'company'
                    UNION ALL
                    SELECT jsonb_build_object('type', 'file', 'id', f.id, 'workspace_id', f.workspace_id,
                        'name', f.name, 'created_at', f.created_at)
                    FROM file f JOIN workspace w ON w.id = f.workspace_id
                    WHERE f.account_id = :a AND w.kind = 'company' AND f.deleted_at IS NULL""", accountId));
            List<UUID> personal = jdbc.sql("""
                    SELECT w.id FROM workspace w JOIN membership m ON m.workspace_id = w.id
                    WHERE m.account_id = :a AND m.state = 'active' AND w.kind = 'personal' AND w.deleted_at IS NULL""")
                    .param("a", accountId).query(UUID.class).list();
            for (UUID workspaceId : personal) {
                workspace(zip, "workspaces/" + workspaceId + "/", workspaceId);
            }
        }
        return bytes.toByteArray();
    }

    /** Full workspace export for its owner. */
    public byte[] workspace(UUID workspaceId) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            workspace(zip, "", workspaceId);
        }
        return bytes.toByteArray();
    }

    private void workspace(ZipOutputStream zip, String prefix, UUID workspaceId) throws IOException {
        text(zip, prefix + "workspace.json", rows("SELECT to_jsonb(w) AS row_json FROM workspace w WHERE w.id = :a",
                workspaceId));
        text(zip, prefix + "members.json", rows("""
                SELECT jsonb_build_object('account_id', m.account_id, 'display_name', a.display_name,
                    'role', m.role, 'state', m.state) AS row_json
                FROM membership m JOIN account a ON a.id = m.account_id WHERE m.workspace_id = :a""", workspaceId));
        for (String table : WORKSPACE_TABLES) {
            text(zip, prefix + table + JSON, rows("SELECT to_jsonb(t) - 'search_vector' AS row_json FROM " + table
                    + " t WHERE t.workspace_id = :a", workspaceId));
        }
        text(zip, prefix + "file.json", rows("SELECT to_jsonb(t) - 'upload_token_hash' AS row_json FROM file t "
                + "WHERE t.workspace_id = :a", workspaceId));
        List<Map<String, Object>> files = jdbc.sql("""
                SELECT f.id, f.name, c.content FROM file f JOIN file_content c ON c.file_id = f.id
                WHERE f.workspace_id = :w AND f.state = 'clean' AND f.deleted_at IS NULL
                  AND f.purpose IN ('attachment', 'artifact') ORDER BY f.created_at""")
                .param("w", workspaceId).query().listOfRows();
        for (Map<String, Object> file : files) {
            zip.putNextEntry(new ZipEntry(prefix + "files/" + file.get("id") + "-"
                    + safe((String) file.get("name"))));
            zip.write((byte[]) file.get("content"));
            zip.closeEntry();
        }
    }

    private String rows(String select, UUID id) {
        return jdbc.sql(ARRAY + select + ") exported").param("a", id).query(String.class).single();
    }

    private static void text(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    static String safe(String name) {
        String cleaned = name.replaceAll("[^\\p{L}\\p{N}._ -]", "_");
        return cleaned.isBlank() ? "fichier" : cleaned;
    }
}
