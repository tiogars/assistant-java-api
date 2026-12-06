package fr.tiogars.domaintemplate.api.artifacts;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import fr.tiogars.domaintemplate.api.files.FileStore;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Cursors;
import fr.tiogars.domaintemplate.api.support.Rows;

/** Files produced by executions (PDF, presentation, diagram, export) and their private download. */
@Service
public class Artifacts {
    public static final String EXPORT = "export";
    static final String COLUMNS = """
            a.id, a.workspace_id, a.execution_id, a.kind, a.file_id, a.created_at, f.name, f.media_type,
            f.size_bytes, f.state, f.expires_at""";

    private final JdbcClient jdbc;
    private final FileStore files;
    private final Cursors cursors;

    public Artifacts(JdbcClient jdbc, FileStore files, Cursors cursors) {
        this.jdbc = jdbc;
        this.files = files;
        this.cursors = cursors;
    }

    /** What an execution produced, before storage. */
    public record Output(String kind, String name, String mediaType, byte[] content) {
    }

    /** Stores the generated content as a clean artifact file; exports expire after 24 hours. */
    @Transactional
    public UUID store(UUID workspaceId, UUID executionId, UUID accountId, Output output) {
        Instant expires = EXPORT.equals(output.kind()) ? Instant.now().plus(FileStore.TEMPORARY) : null;
        UUID fileId;
        try {
            fileId = files.storeGenerated(workspaceId, accountId, output.name(), output.mediaType(),
                    output.content(), EXPORT.equals(output.kind()) ? EXPORT : "artifact", expires);
        } catch (ApiProblem problem) {
            throw new ExecutionFailure(problem.code(), false, problem.getMessage());
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO artifact (id, workspace_id, execution_id, file_id, kind) VALUES (:id, :w, :e, :f, :k)
                ON CONFLICT (execution_id, kind) DO NOTHING""")
                .param("id", id).param("w", workspaceId).param("e", executionId).param("f", fileId)
                .param("k", output.kind()).update();
        return jdbc.sql("SELECT id FROM artifact WHERE execution_id = :e AND kind = :k").param("e", executionId)
                .param("k", output.kind()).query(UUID.class).single();
    }

    public Map<String, Object> list(UUID workspaceId, UUID executionId, String kind, Integer limit, String cursor) {
        int size = Cursors.limit(limit);
        String scope = "artifacts|" + workspaceId + "|" + executionId + "|" + kind;
        Cursors.Position position = cursors.decode(cursor, scope);
        List<Map<String, Object>> rows = jdbc.sql("SELECT " + COLUMNS + """
                 FROM artifact a JOIN file f ON f.id = a.file_id
                WHERE a.workspace_id = :w AND f.deleted_at IS NULL
                  AND (CAST(:e AS uuid) IS NULL OR a.execution_id = :e)
                  AND (CAST(:k AS varchar) IS NULL OR a.kind = :k)
                  AND (CAST(:ca AS timestamptz) IS NULL OR (a.created_at, a.id) < (CAST(:ca AS timestamptz), :cid))
                ORDER BY a.created_at DESC, a.id DESC LIMIT :n""")
                .param("w", workspaceId).param("e", executionId).param("k", kind)
                .param("ca", Rows.timestamp(position.createdAt())).param("cid", position.id())
                .param("n", size + 1).query().listOfRows();
        return cursors.page(rows, size, scope, Artifacts::view);
    }

    public Map<String, Object> find(UUID workspaceId, UUID artifactId) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT " + COLUMNS + """
                 FROM artifact a JOIN file f ON f.id = a.file_id
                WHERE a.id = :id AND a.workspace_id = :w AND f.deleted_at IS NULL""")
                .param("id", artifactId).param("w", workspaceId).query().listOfRows();
        if (rows.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return rows.get(0);
    }

    /** Bytes of the artifact file (410 EXPIRED after expiry). */
    public byte[] content(Map<String, Object> row) {
        Map<String, Object> file = new LinkedHashMap<>(row);
        file.put("id", row.get("file_id"));
        return files.cleanContent(file);
    }

    public static Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("workspace_id", row.get("workspace_id"));
        view.put("execution_id", row.get("execution_id"));
        view.put("kind", row.get("kind"));
        view.put("file_id", row.get("file_id"));
        view.put("name", row.get("name"));
        view.put("media_type", row.get("media_type"));
        view.put("size_bytes", row.get("size_bytes"));
        Instant expires = Rows.instant(row.get("expires_at"));
        view.put("expires_at", expires);
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("capabilities", Map.of("download", expires == null || expires.isAfter(Instant.now())));
        return view;
    }
}
