package fr.tiogars.domaintemplate.api.identity;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.ai.AiGate;
import fr.tiogars.domaintemplate.api.content.Pages;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;

/** Workspaces of the current account: creation, settings (name, AI authorization, budgets) and usage. */
@Service
public class Workspaces {
    static final String COLUMNS = """
            w.id, w.kind, w.name, w.default_project_id, w.ai_allowed, w.ai_daily_token_budget,
            w.voice_daily_seconds_budget, w.storage_limit_bytes, w.storage_used_bytes, w.storage_reserved_bytes,
            w.version, w.created_at, w.updated_at, m.role""";
    private static final String MEMBER_JOIN = """
             FROM workspace w JOIN membership m ON m.workspace_id = w.id
            WHERE m.account_id = :a AND m.state = 'active' AND w.deleted_at IS NULL""";
    private static final String NAME = "name";
    private static final String AI_ALLOWED = "ai_allowed";
    private static final String TOKEN_BUDGET = "ai_daily_token_budget";
    private static final String VOICE_BUDGET = "voice_daily_seconds_budget";
    private static final String DEFAULT_PROJECT = "default_project_id";
    private static final long MAX_BUDGET = 1_000_000_000L;

    private final JdbcClient jdbc;
    private final Access access;
    private final Audit audit;
    private final Pages pages;
    private final AiGate gate;

    public Workspaces(JdbcClient jdbc, Access access, Audit audit, Pages pages, AiGate gate) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.pages = pages;
        this.gate = gate;
    }

    /** All live workspaces where the account has an active membership, oldest first. */
    public List<Map<String, Object>> all(UUID accountId) {
        List<Map<String, Object>> views = new ArrayList<>();
        jdbc.sql("SELECT " + COLUMNS + MEMBER_JOIN + " ORDER BY w.created_at, w.id").param("a", accountId)
                .query().listOfRows().forEach(row -> views.add(view(row)));
        return views;
    }

    public Map<String, Object> page(Integer limit, String cursor) {
        Access.Actor actor = access.account();
        Pages.Query query = new Pages.Query("SELECT " + COLUMNS + MEMBER_JOIN, "w.created_at", "w.id")
                .param("a", actor.accountId());
        return pages.page(query, limit, cursor, "workspaces|" + actor.accountId(), Workspaces::view);
    }

    @Transactional
    public Map<String, Object> create(JsonNode json) {
        Access.Actor actor = access.account();
        Body body = Body.of(json, NAME, "kind");
        String name = body.string(NAME, 1, 120, true);
        String kind = body.string("kind", 1, 16, false);
        if (kind != null && !"company".equals(kind)) {
            throw ApiProblem.validation("kind", "INVALID",
                    "Seul un espace de société peut être créé ; l'espace personnel existe déjà.");
        }
        UUID id = access.createWorkspace(actor.accountId(), "company", name);
        audit.record(id, actor.accountId(), "workspace.created", "workspace", id, Map.of());
        return get(id);
    }

    public Map<String, Object> get(UUID workspaceId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        return view(row(workspaceId, actor.accountId(), false));
    }

    @Transactional
    public Map<String, Object> update(UUID workspaceId, long expected, JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.ADMIN);
        Body body = Body.of(json, NAME, AI_ALLOWED, TOKEN_BUDGET, VOICE_BUDGET, DEFAULT_PROJECT);
        if ((body.has(AI_ALLOWED) || body.has(TOKEN_BUDGET) || body.has(VOICE_BUDGET))
                && !actor.atLeast(Access.OWNER)) {
            throw new ApiProblem(403, "INSUFFICIENT_ROLE",
                    "Seul un propriétaire autorise l'IA et règle les budgets de l'espace.");
        }
        Map<String, Object> current = row(workspaceId, actor.accountId(), true);
        long version = Rows.number(current.get("version"));
        if (version != expected) {
            throw Http.conflict(version);
        }
        String name = body.has(NAME) ? body.string(NAME, 1, 120, true) : (String) current.get(NAME);
        Boolean aiAllowed = body.has(AI_ALLOWED) ? body.bool(AI_ALLOWED, true) : (Boolean) current.get(AI_ALLOWED);
        long tokens = body.has(TOKEN_BUDGET) ? body.integer(TOKEN_BUDGET, 0, MAX_BUDGET, true)
                : Rows.number(current.get(TOKEN_BUDGET));
        long voice = body.has(VOICE_BUDGET) ? body.integer(VOICE_BUDGET, 0, MAX_BUDGET, true)
                : Rows.number(current.get(VOICE_BUDGET));
        UUID defaultProject = (UUID) current.get(DEFAULT_PROJECT);
        if (body.has(DEFAULT_PROJECT)) {
            defaultProject = body.uuid(DEFAULT_PROJECT, true);
            requireActiveProject(workspaceId, defaultProject);
        }
        jdbc.sql("""
                UPDATE workspace SET name = :name, ai_allowed = :ai, ai_daily_token_budget = :tokens,
                    voice_daily_seconds_budget = :voice, default_project_id = :project, version = version + 1,
                    updated_at = now() WHERE id = :w""")
                .param(NAME, name).param("ai", aiAllowed).param("tokens", tokens).param("voice", voice)
                .param("project", defaultProject).param("w", workspaceId).update();
        List<String> fields = new ArrayList<>();
        body.raw().propertyNames().forEach(fields::add);
        audit.record(workspaceId, actor.accountId(), "workspace.updated", "workspace", workspaceId,
                Map.of("fields", fields));
        return view(row(workspaceId, actor.accountId(), false));
    }

    public Map<String, Object> usage(UUID workspaceId) {
        Access.Actor actor = access.require(workspaceId, Access.OWNER);
        Map<String, Object> row = row(workspaceId, actor.accountId(), false);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        Map<String, Object> storage = new LinkedHashMap<>();
        storage.put("used_bytes", row.get("storage_used_bytes"));
        storage.put("reserved_bytes", row.get("storage_reserved_bytes"));
        storage.put("limit_bytes", row.get("storage_limit_bytes"));
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("workspace_id", workspaceId);
        usage.put("period", today.toString());
        usage.put("storage", storage);
        usage.put(AiGate.TOKENS, counter(workspaceId, today, AiGate.TOKENS, row.get(TOKEN_BUDGET)));
        usage.put(AiGate.VOICE_SECONDS, counter(workspaceId, today, AiGate.VOICE_SECONDS, row.get(VOICE_BUDGET)));
        usage.put("ai_policy_version", gate.policyVersion());
        return usage;
    }

    /** Workspace row joined with the account's role; {@code lock} adds FOR UPDATE on the workspace. */
    Map<String, Object> row(UUID workspaceId, UUID accountId, boolean lock) {
        List<Map<String, Object>> found = jdbc.sql("SELECT " + COLUMNS + MEMBER_JOIN + " AND w.id = :w"
                + (lock ? " FOR UPDATE OF w" : "")).param("a", accountId).param("w", workspaceId).query().listOfRows();
        if (found.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return found.get(0);
    }

    static Map<String, Object> view(Map<String, Object> row) {
        String role = (String) row.get("role");
        Access.Actor actor = new Access.Actor(null, null, role);
        boolean company = "company".equals(row.get("kind"));
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("kind", row.get("kind"));
        view.put(NAME, row.get(NAME));
        view.put("role", role);
        view.put(DEFAULT_PROJECT, row.get(DEFAULT_PROJECT));
        view.put(AI_ALLOWED, row.get(AI_ALLOWED));
        view.put(TOKEN_BUDGET, row.get(TOKEN_BUDGET));
        view.put(VOICE_BUDGET, row.get(VOICE_BUDGET));
        view.put("storage_limit_bytes", row.get("storage_limit_bytes"));
        view.put("version", row.get("version"));
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("updated_at", Rows.instant(row.get("updated_at")));
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("edit_content", actor.atLeast(Access.EDITOR));
        capabilities.put("edit_settings", actor.atLeast(Access.ADMIN));
        capabilities.put("manage_members", company && actor.atLeast(Access.ADMIN));
        capabilities.put("manage_ai", actor.atLeast(Access.OWNER));
        capabilities.put("view_usage", actor.atLeast(Access.OWNER));
        view.put("capabilities", capabilities);
        return view;
    }

    private void requireActiveProject(UUID workspaceId, UUID projectId) {
        long found = jdbc.sql("""
                SELECT count(*) FROM project WHERE id = :p AND workspace_id = :w AND deleted_at IS NULL
                    AND archived_at IS NULL""")
                .param("p", projectId).param("w", workspaceId).query(Long.class).single();
        if (found != 1) {
            throw ApiProblem.validation(DEFAULT_PROJECT, "NOT_FOUND",
                    "Le projet par défaut doit être un projet actif de cet espace.");
        }
    }

    private Map<String, Object> counter(UUID workspaceId, LocalDate period, String resource, Object limit) {
        Map<String, Object> row = jdbc.sql("""
                SELECT used, reserved FROM quota_counter WHERE workspace_id = :w AND period = :d AND resource = :r""")
                .param("w", workspaceId).param("d", period).param("r", resource).query().listOfRows().stream()
                .findFirst().orElse(Map.of("used", 0L, "reserved", 0L));
        Map<String, Object> counter = new LinkedHashMap<>();
        counter.put("used", row.get("used"));
        counter.put("reserved", row.get("reserved"));
        counter.put("limit", limit);
        return counter;
    }
}
