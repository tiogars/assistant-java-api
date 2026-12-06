package fr.tiogars.domaintemplate.api.content;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Rows;

/**
 * Full-text search over live notes and completed messages ({@code simple} configuration, web-style query
 * syntax). Results are ordered by last update so that cursor pagination stays stable.
 */
@Service
public class Search {
    private static final String HEADLINE = "'StartSel=«, StopSel=», MaxWords=30, MinWords=10, MaxFragments=1'";
    private static final String NOTES = """
            SELECT 'note' AS type, n.id, n.title,
                ts_headline('simple', CASE WHEN n.body_text = '' THEN n.title ELSE n.body_text END, q.query, """
            + HEADLINE + """
            ) AS excerpt, n.project_id, n.updated_at AS created_at
            FROM note n JOIN project p ON p.id = n.project_id, websearch_to_tsquery('simple', :q) q(query)
            WHERE n.workspace_id = :w AND n.deleted_at IS NULL AND p.deleted_at IS NULL
                AND n.search_vector @@ q.query""";
    private static final String MESSAGES = """
            SELECT 'message' AS type, m.id, c.title, ts_headline('simple', m.text, q.query, """ + HEADLINE + """
            ) AS excerpt, c.project_id, m.updated_at AS created_at
            FROM message m JOIN conversation c ON c.id = m.conversation_id JOIN project p ON p.id = c.project_id,
                websearch_to_tsquery('simple', :q) q(query)
            WHERE m.workspace_id = :w AND m.status = 'completed' AND c.deleted_at IS NULL AND p.deleted_at IS NULL
                AND to_tsvector('simple', m.text) @@ q.query""";
    private static final Set<String> TYPES = Set.of("note", "message");

    private final Access access;
    private final Pages pages;

    public Search(Access access, Pages pages) {
        this.access = access;
        this.pages = pages;
    }

    /** Search criteria of {@code GET W/search}. */
    public record Criteria(String q, UUID projectId, String type, UUID tagId) {
    }

    public Map<String, Object> search(UUID workspaceId, Criteria criteria, Integer limit, String cursor) {
        access.require(workspaceId, Access.READER);
        String q = criteria.q() == null ? "" : criteria.q().strip();
        if (q.length() < 2 || q.length() > 200) {
            throw ApiProblem.validation("q", "LENGTH", "La recherche doit contenir entre 2 et 200 caractères.");
        }
        if (criteria.type() != null && !TYPES.contains(criteria.type())) {
            throw ApiProblem.validation("type", "INVALID", "type doit valoir note ou message.");
        }
        String project = criteria.projectId() == null ? "" : " AND p.id = :p";
        String notes = NOTES + project + (criteria.tagId() == null ? ""
                : " AND EXISTS (SELECT 1 FROM note_tag nt WHERE nt.note_id = n.id AND nt.tag_id = :t)");
        boolean withNotes = criteria.type() == null || "note".equals(criteria.type());
        boolean withMessages = criteria.tagId() == null
                && (criteria.type() == null || "message".equals(criteria.type()));
        String union = withNotes && withMessages ? notes + " UNION ALL " + MESSAGES + project
                : withNotes ? notes : MESSAGES + project;
        Pages.Query query = new Pages.Query("SELECT * FROM (" + union + ") r WHERE true", "r.created_at", "r.id")
                .param("w", workspaceId).param("q", q);
        if (criteria.projectId() != null) {
            query = query.param("p", criteria.projectId());
        }
        if (criteria.tagId() != null && withNotes) {
            query = query.param("t", criteria.tagId());
        }
        return pages.page(query, limit, cursor, "search|" + workspaceId + "|" + criteria, Search::view);
    }

    private static Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("type", row.get("type"));
        view.put("id", row.get("id"));
        view.put("title", row.get("title"));
        view.put("excerpt", row.get("excerpt"));
        view.put("project_id", row.get("project_id"));
        view.put("updated_at", Rows.instant(row.get("created_at")));
        return view;
    }
}
