package fr.tiogars.domaintemplate.api.execution;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fr.tiogars.domaintemplate.api.support.Cursors;
import fr.tiogars.domaintemplate.api.support.Rows;

/** Keyset pagination (created_at DESC, id DESC) over a single-table query with signed cursors. */
@Component
public class Pages {
    private final JdbcClient jdbc;
    private final Cursors cursors;

    public Pages(JdbcClient jdbc, Cursors cursors) {
        this.jdbc = jdbc;
        this.cursors = cursors;
    }

    /**
     * Runs {@code select} (a SELECT ending with its WHERE conditions) with {@code params}, appends the keyset
     * condition and order, and returns the {items, next_cursor} envelope.
     */
    public Map<String, Object> page(String select, Map<String, Object> params, Integer limit, String cursor,
            String scope, Function<Map<String, Object>, Map<String, Object>> view) {
        int size = Cursors.limit(limit);
        Cursors.Position position = cursors.decode(cursor, scope);
        String sql = select + (position.first() ? "" : " AND (created_at, id) < (:cursor_at, :cursor_id)")
                + " ORDER BY created_at DESC, id DESC LIMIT :page_limit";
        JdbcClient.StatementSpec statement = jdbc.sql(sql).param("page_limit", size + 1);
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            statement = statement.param(entry.getKey(), entry.getValue());
        }
        if (!position.first()) {
            statement = statement.param("cursor_at", Rows.timestamp(position.createdAt()))
                    .param("cursor_id", position.id());
        }
        List<Map<String, Object>> rows = statement.query().listOfRows();
        return cursors.page(rows, size, scope, view);
    }
}
