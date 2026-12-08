package fr.tiogars.domaintemplate.domains.assistant;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class HistoricalWriteGuard {
    private final JdbcClient jdbc;

    public HistoricalWriteGuard(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void requireWritable() {
        jdbc.sql("SELECT pg_advisory_xact_lock(735602141)").query().listOfRows();
        if (jdbc.sql("SELECT to_regclass('assistant.historical_import') IS NOT NULL").query(Boolean.class).single()
                && jdbc.sql("SELECT EXISTS (SELECT 1 FROM assistant.historical_import WHERE completed_at IS NOT NULL)")
                        .query(Boolean.class).single()) {
            throw new AssistantProblem(409, "HISTORY_READ_ONLY", "Historical state is read only after import.");
        }
    }
}
