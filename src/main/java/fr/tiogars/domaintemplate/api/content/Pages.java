package fr.tiogars.domaintemplate.api.content;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fr.tiogars.domaintemplate.api.support.Cursors;
import fr.tiogars.domaintemplate.api.support.Rows;

/** Runs keyset-paginated list queries (created_at DESC, id DESC) and builds the {items, next_cursor} envelope. */
@Component("contentPages")
public class Pages {
    private final JdbcClient jdbc;
    private final Cursors cursors;

    public Pages(JdbcClient jdbc, Cursors cursors) {
        this.jdbc = jdbc;
        this.cursors = cursors;
    }

    /**
     * A list query: {@code select} ends with a WHERE clause (use {@code WHERE true} if needed) and its rows
     * expose {@code created_at} and {@code id}, computed by the {@code createdColumn} / {@code idColumn}
     * expressions used for ordering and the keyset predicate.
     */
    public record Query(String select, String createdColumn, String idColumn, Map<String, Object> params) {
        public Query(String select, String createdColumn, String idColumn) {
            this(select, createdColumn, idColumn, new LinkedHashMap<>());
        }

        public Query param(String name, Object value) {
            params.put(name, value);
            return this;
        }
    }

    public Map<String, Object> page(Query query, Integer limit, String cursor, String scope,
            Function<Map<String, Object>, Map<String, Object>> view) {
        int size = Cursors.limit(limit);
        Cursors.Position position = cursors.decode(cursor, scope);
        StringBuilder sql = new StringBuilder(query.select());
        Map<String, Object> params = new LinkedHashMap<>(query.params());
        if (!position.first()) {
            sql.append(" AND (").append(query.createdColumn()).append(", ").append(query.idColumn())
                    .append(") < (:cursor_at, :cursor_id)");
            params.put("cursor_at", Rows.timestamp(position.createdAt()));
            params.put("cursor_id", position.id());
        }
        sql.append(" ORDER BY ").append(query.createdColumn()).append(" DESC, ").append(query.idColumn())
                .append(" DESC LIMIT ").append(size + 1);
        List<Map<String, Object>> rows = jdbc.sql(sql.toString()).params(params).query().listOfRows();
        return cursors.page(rows, size, scope, view);
    }
}
