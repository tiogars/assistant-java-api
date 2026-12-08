package fr.tiogars.domaintemplate.api.conversation;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Rows;

/** Bounded project reads. No tool accepts SQL, a workspace or an arbitrary URL. */
@Service
public class ChatDocuments {
    public static final int PAGE_SIZE = 20;
    public static final int TEXT_SIZE = 6000;
    private static final int PDF_PAGES = 200;
    private static final int PDF_TEXT = 500_000;
    private static final Set<String> TYPES = Set.of("note", "task", "message", "pdf");
    private final JdbcClient jdbc;
    private final Rows rows;
    private final ChatScope scopes;
    private final TransactionTemplate transactions;

    public ChatDocuments(JdbcClient jdbc, Rows rows, ChatScope scopes, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.rows = rows;
        this.scopes = scopes;
        this.transactions = transactions;
    }

    private static final String PDF_FROM = """
            FROM file f JOIN (
              SELECT nf.file_id, n.project_id FROM note_file nf JOIN note n ON n.id = nf.note_id
              JOIN project p ON p.id = n.project_id
              WHERE n.workspace_id = :w AND n.deleted_at IS NULL AND p.deleted_at IS NULL
              UNION
              SELECT mf.file_id, c.project_id FROM message_file mf JOIN message m ON m.id = mf.message_id
              JOIN conversation c ON c.id = m.conversation_id JOIN project p ON p.id = c.project_id
              WHERE m.workspace_id = :w AND c.deleted_at IS NULL AND p.deleted_at IS NULL
                AND m.context_version = c.context_version
                AND m.context_project_ids <@ CAST(:projects AS uuid[])
            ) link ON link.file_id = f.id
            WHERE f.workspace_id = :w AND f.deleted_at IS NULL AND f.state = 'clean'
              AND f.media_type = 'application/pdf' AND link.project_id = ANY(CAST(:projects AS uuid[]))
              AND (f.expires_at IS NULL OR f.expires_at > now())
            """;

    public Map<String, Object> search(ChatScope.Scope scope, String type, String query, int offset) {
        type(type);
        String sql = switch (type) {
            case "note" -> """
                    SELECT n.id, n.project_id, n.title, n.version, n.body_text AS text
                    FROM note n JOIN project p ON p.id = n.project_id
                    WHERE n.workspace_id = :w AND n.deleted_at IS NULL AND p.deleted_at IS NULL
                      AND n.project_id = ANY(CAST(:projects AS uuid[]))
                      AND (:q = '' OR n.search_vector @@ websearch_to_tsquery('simple', :q))
                    ORDER BY n.updated_at DESC, n.id""";
            case "task" -> """
                    SELECT t.id, t.project_id, t.name AS title, t.version, t.instructions AS text
                    FROM task t JOIN project p ON p.id = t.project_id
                    WHERE t.workspace_id = :w AND t.deleted_at IS NULL AND p.deleted_at IS NULL
                      AND t.project_id = ANY(CAST(:projects AS uuid[]))
                      AND (:q = '' OR to_tsvector('simple', t.name || ' ' || t.instructions)
                        @@ websearch_to_tsquery('simple', :q))
                    ORDER BY t.updated_at DESC, t.id""";
            case "message" -> """
                    SELECT m.id, c.project_id, c.title, m.sequence_no AS version, m.text
                    FROM message m JOIN conversation c ON c.id = m.conversation_id
                    JOIN project p ON p.id = c.project_id
                    WHERE m.workspace_id = :w AND c.deleted_at IS NULL AND p.deleted_at IS NULL
                      AND m.status = 'completed' AND m.context_version = c.context_version
                      AND m.context_project_ids <@ CAST(:projects AS uuid[])
                      AND c.project_id = ANY(CAST(:projects AS uuid[]))
                      AND (:q = '' OR to_tsvector('simple', m.text) @@ websearch_to_tsquery('simple', :q))
                    ORDER BY m.created_at DESC, m.id""";
            default -> """
                    SELECT DISTINCT f.id, link.project_id, f.name AS title, 1::bigint AS version,
                      'PDF : ' || f.pdf_index_state || COALESCE(' (' || f.pdf_index_error || ')', '') AS text
                    """ + PDF_FROM + """
                      AND (:q = '' OR to_tsvector('simple', f.name) @@ websearch_to_tsquery('simple', :q)
                        OR EXISTS (SELECT 1 FROM pdf_text_page pt WHERE pt.file_id = f.id AND pt.sha256 = f.sha256
                          AND pt.search_vector @@ websearch_to_tsquery('simple', :q)))
                    ORDER BY f.id, link.project_id""";
        };
        List<Map<String, Object>> found = jdbc.sql(sql + " LIMIT :limit OFFSET :offset")
                .param("w", scope.workspaceId()).param("projects", ChatScope.array(scope.projects()))
                .param("q", query).param("limit", PAGE_SIZE + 1).param("offset", offset).query().listOfRows();
        List<Map<String, Object>> items = found.stream().limit(PAGE_SIZE).map(row -> source(type, row, 0)).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("next_offset", found.size() > PAGE_SIZE ? offset + PAGE_SIZE : null);
        result.put("pdf_search", "Les PDF non encore lus sont recherchables par nom, puis par leur texte après lecture.");
        return result;
    }

    public Map<String, Object> read(ChatScope.Scope scope, String type, UUID id, int offset) {
        type(type);
        if ("pdf".equals(type)) {
            return pdf(scope, id, offset);
        }
        String sql = switch (type) {
            case "note" -> """
                    SELECT n.id, n.project_id, n.title, n.version, n.body_text AS text, n.blocks
                    FROM note n JOIN project p ON p.id = n.project_id
                    WHERE n.id = :id AND n.workspace_id = :w AND n.deleted_at IS NULL AND p.deleted_at IS NULL""";
            case "task" -> """
                    SELECT t.id, t.project_id, t.name AS title, t.version, t.instructions AS text,
                      t.kind, t.config, t.schedule, t.enabled
                    FROM task t JOIN project p ON p.id = t.project_id
                    WHERE t.id = :id AND t.workspace_id = :w AND t.deleted_at IS NULL AND p.deleted_at IS NULL""";
            default -> """
                    SELECT m.id, c.project_id, c.title, m.sequence_no AS version, m.text, m.conversation_id
                    FROM message m JOIN conversation c ON c.id = m.conversation_id
                    JOIN project p ON p.id = c.project_id
                    WHERE m.id = :id AND m.workspace_id = :w AND m.status = 'completed'
                      AND c.deleted_at IS NULL AND p.deleted_at IS NULL
                      AND m.context_version = c.context_version
                      AND m.context_project_ids <@ CAST(:projects AS uuid[])""";
        };
        var statement = jdbc.sql(sql).param("id", id).param("w", scope.workspaceId());
        if ("message".equals(type)) {
            statement = statement.param("projects", ChatScope.array(scope.projects()));
        }
        Map<String, Object> row = statement.query().listOfRows().stream().findFirst()
                .orElseThrow(ApiProblem::notFound);
        scopes.project(scope, (UUID) row.get("project_id"), false);
        Map<String, Object> result = source(type, row, offset);
        if ("note".equals(type)) {
            var blocks = rows.json(row.get("blocks"));
            boolean complete = blocks.toString().length() <= TEXT_SIZE;
            result.put("blocks_complete", complete);
            if (complete) {
                result.put("blocks", blocks);
            }
        }
        if ("task".equals(type)) {
            result.put("kind", row.get("kind"));
            result.put("config", rows.json(row.get("config")));
            result.put("schedule", rows.json(row.get("schedule")));
            result.put("enabled", row.get("enabled"));
        }
        return result;
    }

    private Map<String, Object> pdf(ChatScope.Scope scope, UUID id, int page) {
        Map<String, Object> file = jdbc.sql("SELECT f.*, link.project_id " + PDF_FROM + " AND f.id = :id LIMIT 1")
                .param("w", scope.workspaceId()).param("projects", ChatScope.array(scope.projects()))
                .param("id", id).query().listOfRows().stream().findFirst().orElseThrow(ApiProblem::notFound);
        long indexed = jdbc.sql("SELECT count(*) FROM pdf_text_page WHERE file_id = :id AND sha256 = :sha")
                .param("id", id).param("sha", file.get("sha256")).query(Long.class).single();
        if (indexed == 0) {
            index(file);
        }
        int requested = page == 0 ? 1 : page;
        Map<String, Object> row = jdbc.sql("""
                SELECT :id AS id, :project AS project_id, :name AS title, 1::bigint AS version, text, page_no
                FROM pdf_text_page WHERE file_id = :id AND sha256 = :sha AND page_no = :page""")
                .param("id", id).param("project", file.get("project_id")).param("name", file.get("name"))
                .param("sha", file.get("sha256")).param("page", requested).query().listOfRows().stream()
                .findFirst().orElseThrow(() -> ApiProblem.validation("offset", "NOT_FOUND", "Page PDF absente."));
        Map<String, Object> result = source("pdf", row, 0);
        result.put("page", requested);
        result.put("sha256", file.get("sha256"));
        result.put("next_page", jdbc.sql("""
                SELECT min(page_no) FROM pdf_text_page WHERE file_id = :id AND page_no > :p""")
                .param("id", id).param("p", requested).query(Integer.class).optional().orElse(null));
        return result;
    }

    void index(Map<String, Object> file) {
        try {
            extract(file);
            jdbc.sql("UPDATE file SET pdf_index_state = 'ready', pdf_index_error = NULL WHERE id = :id")
                    .param("id", file.get("id")).update();
        } catch (ExecutionFailure failure) {
            jdbc.sql("UPDATE file SET pdf_index_state = 'failed', pdf_index_error = :error WHERE id = :id")
                    .param("id", file.get("id")).param("error", failure.code()).update();
            throw failure;
        }
    }

    private void extract(Map<String, Object> file) {
        if (Rows.number(file.get("size_bytes")) > 10 * 1024 * 1024) {
            throw pdfFailure("PDF_TOO_LARGE", "PDF de plus de 10 Mio : extraction refusée.");
        }
        byte[] bytes = jdbc.sql("SELECT content FROM file_content WHERE file_id = :id")
                .param("id", file.get("id")).query((rs, index) -> rs.getBytes(1)).optional()
                .orElseThrow(ApiProblem::notFound);
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        List<String> pages = new ArrayList<>();
        try (PDDocument document = Loader.loadPDF(bytes)) {
            if (document.isEncrypted() || !document.getCurrentAccessPermission().canExtractContent()) {
                throw pdfFailure("PDF_ENCRYPTED", "Extraction du PDF non autorisée.");
            }
            if (document.getNumberOfPages() > PDF_PAGES) {
                throw pdfFailure("PDF_TOO_LARGE", "200 pages maximum par PDF.");
            }
            PDFTextStripper stripper = new PDFTextStripper();
            int total = 0;
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                if (Instant.now().isAfter(deadline)) {
                    throw pdfFailure("PDF_TIMEOUT", "Délai d'extraction PDF dépassé.");
                }
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = stripper.getText(document);
                total += text.length();
                if (total > PDF_TEXT || text.length() > TEXT_SIZE) {
                    throw pdfFailure("PDF_TOO_LARGE", "Texte PDF trop volumineux ; découpez le document.");
                }
                pages.add(text);
            }
            if (total == 0 || pages.stream().allMatch(String::isBlank)) {
                throw pdfFailure("PDF_NO_TEXT", "Ce PDF ne contient pas de texte exploitable (OCR non disponible).");
            }
        } catch (org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException encrypted) {
            throw pdfFailure("PDF_ENCRYPTED", "Ce PDF nécessite un mot de passe.");
        } catch (IOException invalid) {
            throw pdfFailure("PDF_UNREADABLE", "Impossible de lire ce PDF.");
        }
        transactions.executeWithoutResult(status -> {
            jdbc.sql("SELECT id FROM file WHERE id = :id FOR UPDATE")
                    .param("id", file.get("id")).query(UUID.class).single();
            jdbc.sql("DELETE FROM pdf_text_page WHERE file_id = :id").param("id", file.get("id")).update();
            for (int index = 0; index < pages.size(); index++) {
                jdbc.sql("INSERT INTO pdf_text_page (file_id, sha256, page_no, text) VALUES (:id, :sha, :p, :t)")
                        .param("id", file.get("id")).param("sha", file.get("sha256")).param("p", index + 1)
                        .param("t", pages.get(index)).update();
            }
        });
    }

    private static ExecutionFailure pdfFailure(String code, String message) {
        return new ExecutionFailure(code, false, message);
    }

    private static void type(String type) {
        if (!TYPES.contains(type)) {
            throw ApiProblem.validation("type", "INVALID", "Type documentaire inconnu.");
        }
    }

    private static Map<String, Object> source(String type, Map<String, Object> row, int offset) {
        String text = (String) row.get("text");
        if (offset > text.length()) {
            throw ApiProblem.validation("offset", "RANGE", "Position au-delà du texte.");
        }
        Map<String, Object> source = new LinkedHashMap<>();
        for (String field : List.of("id", "project_id", "title", "version")) {
            source.put(field, row.get(field));
        }
        source.put("type", type);
        source.put("offset", offset);
        source.put("text", text.substring(offset, Math.min(offset + TEXT_SIZE, text.length())));
        source.put("next_offset", offset + TEXT_SIZE < text.length() ? offset + TEXT_SIZE : null);
        return source;
    }
}
