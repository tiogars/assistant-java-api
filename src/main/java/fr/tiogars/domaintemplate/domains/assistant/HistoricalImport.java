package fr.tiogars.domaintemplate.domains.assistant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.content.NoteBlocks;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Explicit, one-way migration of the deployment's global backup, not an authorization source. */
@Service
public class HistoricalImport {
    private final JdbcClient jdbc;
    private final Access access;
    private final ObjectMapper mapper;
    private final String administrator;

    public HistoricalImport(JdbcClient jdbc, Access access, ObjectMapper mapper,
            @Value("${app.admin.username}") String administrator) {
        this.jdbc = jdbc;
        this.access = access;
        this.mapper = mapper;
        this.administrator = administrator;
    }

    public record Selection(Map<String, UUID> targets) { }
    public record Confirmation(boolean confirmed, long sourceVersion, String sourceHash) { }
    private record Source(long version, String hash, AssistantState state) { }

    private Access.Actor administrator() {
        if (!Access.username().filter(administrator::equals).isPresent()) {
            throw new ApiProblem(403, "INSUFFICIENT_ROLE", "Seul le compte de déploiement peut reprendre le document global.");
        }
        return access.account();
    }

    private Source source() {
        if (!jdbc.sql("SELECT to_regclass('public.assistant_state') IS NOT NULL").query(Boolean.class).single()) {
            throw new ApiProblem(404, "HISTORY_NOT_FOUND", "Aucun document historique.");
        }
        var records = jdbc.sql("SELECT version, payload::text AS payload FROM public.assistant_state WHERE id = :id FOR UPDATE")
                .param("id", AssistantStateEntity.ACCOUNT_ID).query().listOfRows();
        if (records.isEmpty()) throw new ApiProblem(404, "HISTORY_NOT_FOUND", "Aucun document historique.");
        var row = records.getFirst();
        String payload = (String) row.get("payload");
        return new Source(Rows.number(row.get("version")), hash(payload), mapper.readValue(payload, AssistantState.class));
    }

    static String hash(String payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private void lock() {
        jdbc.sql("SELECT pg_advisory_xact_lock(735602141)").query().listOfRows();
    }

    private void targets(Map<String, UUID> targets) {
        if (targets == null || !targets.keySet().equals(java.util.Set.of("personnel", "societe"))
                || targets.values().stream().anyMatch(java.util.Objects::isNull)) {
            throw ApiProblem.validation("targets", "REQUIRED", "Choisissez explicitement les deux espaces cibles.");
        }
        for (UUID workspace : targets.values()) {
            access.require(workspace, Access.OWNER);
            // Hold membership/workspace locks through commit, including concurrent revocation.
            jdbc.sql("SELECT id FROM workspace WHERE id = :w AND deleted_at IS NULL FOR UPDATE")
                    .param("w", workspace).query(UUID.class).single();
            jdbc.sql("SELECT account_id FROM membership WHERE workspace_id = :w AND account_id = :a FOR UPDATE")
                    .param("w", workspace).param("a", access.account().accountId()).query(UUID.class).single();
            access.require(workspace, Access.OWNER);
        }
    }

    @Transactional
    public Map<String, Object> preview(Selection selection) {
        var actor = administrator();
        lock();
        targets(selection.targets());
        Source source = source();
        List<String> issues = issues(source.state(), selection.targets());
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO historical_import (id, account_id, source_version, source_hash, targets)
                VALUES (:id, :a, :v, :h, CAST(:t AS jsonb))""")
                .param("id", id).param("a", actor.accountId()).param("v", source.version()).param("h", source.hash())
                .param("t", mapper.writeValueAsString(selection.targets())).update();
        return Map.of("id", id, "sourceVersion", source.version(), "sourceHash", source.hash(),
                "targets", selection.targets(), "issues", issues, "source", source.state(),
                "completed", completed(), "warnings", List.of(
                        "Les discussions sont conservées comme préparations en lecture seule, jamais comme contexte de chat.",
                        "Les tâches deviennent des rappels suspendus, sans exécution ni activation IA.",
                        "Les projets par défaut historiques deviennent des projets distincts ; aucun contenu existant n'est fusionné."));
    }

    private List<String> issues(AssistantState state, Map<String, UUID> targets) {
        List<String> issues = incompatibilities(state);
        for (var item : state.classifications()) {
            String table = "category".equals(item.kind()) ? "category" : "tag";
            if (jdbc.sql("SELECT count(*) FROM " + table + " WHERE workspace_id = :w AND normalized_name = :n")
                    .param("w", targets.get(item.workspace())).param("n", normalize(item.name()))
                    .query(Long.class).single() > 0) {
                issues.add("Classement déjà présent : " + item.name() + " (aucune fusion automatique).");
            }
        }
        var names = new java.util.HashSet<String>();
        for (var item : state.classifications()) {
            if (!names.add(targets.get(item.workspace()) + "|" + item.kind() + "|" + normalize(item.name())))
                issues.add("Collision entre classements cibles : " + item.name());
        }
        for (var note : state.notes()) {
            validateBlocks(note.id(), note.blocks(), issues);
            for (var revision : note.revisions()) validateBlocks(note.id() + "/" + revision.version(), revision.blocks(), issues);
        }
        return issues;
    }

    private void validateBlocks(String path, List<AssistantState.Block> blocks, List<String> issues) {
        try {
            NoteBlocks.validate(mapper.valueToTree(blocks(blocks)), path);
        } catch (ApiProblem exception) {
            issues.add(path + " : " + exception.getMessage());
        }
    }

    private boolean completed() {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM historical_import WHERE completed_at IS NOT NULL)")
                .query(Boolean.class).single();
    }

    @Transactional
    public Map<String, Object> confirm(UUID id, Confirmation confirmation) {
        var actor = administrator();
        lock();
        var receipt = jdbc.sql("SELECT * FROM historical_import WHERE id = :id AND account_id = :a FOR UPDATE")
                .param("id", id).param("a", actor.accountId()).query().listOfRows();
        if (receipt.isEmpty()) throw ApiProblem.notFound();
        var record = receipt.getFirst();
        if (confirmation == null || !confirmation.confirmed()
                || confirmation.sourceVersion() != Rows.number(record.get("source_version"))
                || !java.util.Objects.equals(confirmation.sourceHash(), record.get("source_hash"))) {
            throw new ApiProblem(409, "IMPORT_CONFIRMATION_REQUIRED", "Confirmez la prévisualisation versionnée.");
        }
        Map<String, UUID> selected = new LinkedHashMap<>();
        JsonNode values = mapper.readTree(record.get("targets").toString());
        values.propertyNames().forEach(name -> selected.put(name, UUID.fromString(values.get(name).stringValue())));
        targets(selected);
        if (record.get("completed_at") != null) return receipt(id);
        if (completed()) throw new ApiProblem(409, "HISTORY_ALREADY_IMPORTED", "Le document global a déjà été importé.");
        Source source = source();
        if (source.version() != confirmation.sourceVersion() || !source.hash().equals(confirmation.sourceHash())) {
            throw new ApiProblem(409, "SOURCE_CHANGED", "Le document source a changé. Prévisualisez à nouveau.");
        }
        List<String> issues = issues(source.state(), selected);
        if (!issues.isEmpty()) throw new ApiProblem(422, "INCOMPATIBLE_HISTORY", String.join("\n", issues));
        importState(id, actor.accountId(), selected, source.state());
        jdbc.sql("""
                DO $$ BEGIN
                    IF NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid = 'public.assistant_state'::regclass
                        AND tgname = 'assistant_state_import_guard') THEN
                        CREATE TRIGGER assistant_state_import_guard BEFORE INSERT OR UPDATE OR DELETE
                            ON public.assistant_state FOR EACH STATEMENT
                            EXECUTE FUNCTION public.protect_imported_assistant_state();
                    END IF;
                END $$""").update();
        jdbc.sql("UPDATE historical_import SET completed_at = now() WHERE id = :id").param("id", id).update();
        return receipt(id);
    }

    private Map<String, Object> receipt(UUID id) {
        return Map.of("id", id, "completed", true, "mappings",
                jdbc.sql("SELECT kind, legacy_id, workspace_id, resource_id FROM historical_mapping WHERE import_id = :id")
                        .param("id", id).query().listOfRows());
    }

    static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    static List<String> incompatibilities(AssistantState state) {
        List<String> issues = new ArrayList<>();
        for (var c : state.classifications()) {
            if (c.name().length() > 60 || normalize(c.name()).length() > 60)
                issues.add("Classement " + c.id() + " : 60 caractères maximum.");
        }
        for (var p : state.projects()) {
            if (p.description().length() > 2000) issues.add("Projet " + p.id() + " : description trop longue.");
        }
        for (var n : state.notes()) {
            inspect(n.id(), n.blocks(), issues);
            for (var r : n.revisions()) {
                inspect(n.id() + "/révision/" + r.version(), r.blocks(), issues);
            }
        }
        for (var t : state.tasks()) {
            if (t.name().length() > 120 || t.instructions().length() > 4000)
                issues.add("Tâche " + t.id() + " : nom limité à 120, instructions à 4000 caractères.");
        }
        return issues;
    }

    private static void inspect(String path, List<AssistantState.Block> blocks, List<String> issues) {
        for (var b : blocks) {
            if ("image".equals(b.type()) || "video".equals(b.type())) {
                issues.add(path + "/" + b.id() + " : média distant incompatible avec une pièce jointe locale ; aucun téléchargement.");
            }
            if ("link".equals(b.type()) && (!b.text().startsWith("https://") || b.text().length() > 2048))
                issues.add(path + "/" + b.id() + " : le contrat cible requiert un lien HTTPS de 2048 caractères maximum.");
            if ("checklist".equals(b.type()) && b.text().length() > 2000)
                issues.add(path + "/" + b.id() + " : élément de liste limité à 2000 caractères.");
        }
    }

    static List<Map<String, Object>> blocks(List<AssistantState.Block> source) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (var block : source) {
            String id = UUID.nameUUIDFromBytes(("historical-block:" + block.id()).getBytes(StandardCharsets.UTF_8)).toString();
            switch (block.type()) {
                case "text" -> result.add(Map.of("id", id, "type", "text", "text", block.text()));
                case "link" -> result.add(Map.of("id", id, "type", "link", "url", block.text()));
                case "checklist" -> result.add(Map.of("id", id, "type", "checklist", "items", List.of(
                        Map.of("id", id, "text", block.text(), "checked", Boolean.TRUE.equals(block.checked())))));
                default -> throw new ApiProblem(422, "INCOMPATIBLE_HISTORY", "Conversion de bloc non fidèle.");
            }
        }
        return result;
    }

    private UUID mapping(UUID batch, String kind, String legacy, UUID workspace) {
        UUID id = UUID.randomUUID();
        mapping(batch, kind, legacy, workspace, id);
        return id;
    }

    private void mapping(UUID batch, String kind, String legacy, UUID workspace, UUID id) {
        jdbc.sql("INSERT INTO historical_mapping VALUES (:b, :k, :l, :w, :id)")
                .param("b", batch).param("k", kind).param("l", legacy).param("w", workspace).param("id", id).update();
    }

    private UUID ref(Map<String, UUID> ids, String id) {
        if (id == null || id.isEmpty()) return null;
        UUID found = ids.get(id);
        if (found == null) throw new ApiProblem(422, "INCOMPATIBLE_HISTORY", "Référence historique manquante : " + id);
        return found;
    }

    private void importState(UUID batch, UUID actor, Map<String, UUID> targets, AssistantState state) {
        Map<String, UUID> projects = new LinkedHashMap<>();
        Map<String, UUID> classifications = new LinkedHashMap<>();
        for (var p : state.projects()) {
            UUID w = targets.get(p.workspace());
            UUID id = mapping(batch, "project", p.id(), w);
            projects.put(p.id(), id);
            jdbc.sql("""
                    INSERT INTO project (id, workspace_id, name, description, archived_at, created_by)
                    VALUES (:id, :w, :n, :d, :archived, :a)""")
                    .param("id", id).param("w", w).param("n", p.name()).param("d", p.description())
                    .param("archived", p.archived() ? Rows.timestamp(Instant.now()) : null).param("a", actor).update();
        }
        for (var c : state.classifications()) {
            UUID w = targets.get(c.workspace());
            UUID id = mapping(batch, c.kind(), c.id(), w);
            classifications.put(c.id(), id);
            String table = "category".equals(c.kind()) ? "category" : "tag";
            jdbc.sql("INSERT INTO " + table + " (id, workspace_id, name, normalized_name) VALUES (:id, :w, :n, :norm)")
                    .param("id", id).param("w", w).param("n", c.name()).param("norm", normalize(c.name())).update();
        }
        for (var n : state.notes()) {
            UUID w = targets.get(n.workspace());
            Map<String, AssistantState.Block> allBlocks = new LinkedHashMap<>();
            n.blocks().forEach(b -> allBlocks.put(b.id(), b));
            n.revisions().forEach(r -> r.blocks().forEach(b -> allBlocks.put(b.id(), b)));
            for (var b : allBlocks.values()) {
                mapping(batch, "block", b.id(), w, UUID.nameUUIDFromBytes(
                        ("historical-block:" + b.id()).getBytes(StandardCharsets.UTF_8)));
            }
            for (var revision : n.revisions()) {
                if (!revision.category().isEmpty() && !classifications.containsKey(revision.category())) {
                    classifications.put(revision.category(), mapping(batch, "retired_category", revision.category(), w));
                }
                for (String tag : revision.tags()) {
                    if (!classifications.containsKey(tag)) classifications.put(tag, mapping(batch, "retired_tag", tag, w));
                }
            }
            UUID id = mapping(batch, "note", n.id(), w);
            var content = mapper.valueToTree(blocks(n.blocks()));
            String plain = NoteBlocks.validate(content, "blocks").plainText();
            jdbc.sql("""
                    INSERT INTO note (id, workspace_id, project_id, category_id, title, blocks, body_text,
                        deleted_at, created_by, version, updated_at)
                    VALUES (:id, :w, :p, :c, :title, CAST(:blocks AS jsonb), :text, :deleted, :a, :v, :updated)""")
                    .param("id", id).param("w", w).param("p", ref(projects, n.project()))
                    .param("c", ref(classifications, n.category())).param("title", n.title()).param("blocks", content.toString())
                    .param("text", plain).param("deleted", n.deleted() ? Rows.timestamp(Instant.now()) : null)
                    .param("a", actor).param("v", n.version()).param("updated", Rows.timestamp(Instant.parse(n.updatedAt()))).update();
            for (String tag : n.tags()) {
                jdbc.sql("INSERT INTO note_tag VALUES (:w, :n, :t)").param("w", w).param("n", id)
                        .param("t", ref(classifications, tag)).update();
            }
            for (var r : n.revisions()) {
                var revisionBlocks = mapper.valueToTree(blocks(r.blocks()));
                NoteBlocks.validate(revisionBlocks, "blocks");
                // Snapshot UUIDs intentionally have no FK to live classifications.
                String tags = "{" + String.join(",", r.tags().stream().map(t -> classifications.get(t))
                        .filter(java.util.Objects::nonNull).map(UUID::toString).toList()) + "}";
                jdbc.sql("""
                        INSERT INTO note_revision (id, workspace_id, note_id, revision_no, title, blocks,
                            project_id_snapshot, category_id_snapshot, tag_ids_snapshot, actor_id, origin, created_at)
                        VALUES (:id, :w, :n, :v, :t, CAST(:b AS jsonb), :p, :c, CAST(:tags AS uuid[]), :a, 'manual', :at)""")
                        .param("id", UUID.randomUUID()).param("w", w).param("n", id).param("v", r.version())
                        .param("t", r.title()).param("b", revisionBlocks.toString()).param("p", ref(projects, n.project()))
                        .param("c", classifications.get(r.category())).param("tags", tags).param("a", actor)
                        .param("at", Rows.timestamp(Instant.parse(r.updatedAt()))).update();
            }
        }
        for (var d : state.discussions()) {
            UUID w = targets.get(d.workspace());
            UUID id = mapping(batch, "preparation", d.id(), w);
            var prepared = new AssistantState.Discussion(id.toString(), w.toString(), ref(projects, d.project()).toString(),
                    d.title(), d.subject(), d.messages());
            jdbc.sql("INSERT INTO historical_preparation VALUES (:id, :w, :p, CAST(:body AS jsonb))")
                    .param("id", id).param("w", w).param("p", ref(projects, d.project()))
                    .param("body", mapper.writeValueAsString(prepared)).update();
        }
        for (var t : state.tasks()) {
            UUID w = targets.get(t.workspace());
            UUID id = mapping(batch, "task", t.id(), w);
            Map<String, Object> schedule = new LinkedHashMap<>();
            schedule.put("frequency", t.recurrence());
            schedule.put("local_time", t.time());
            schedule.put("timezone", t.timezone());
            schedule.put("weekdays", "weekly".equals(t.recurrence())
                    ? List.of("0".equals(t.weekday()) ? 7 : Integer.parseInt(t.weekday())) : List.of());
            schedule.put("enabled", false);
            jdbc.sql("""
                    INSERT INTO task (id, workspace_id, project_id, name, kind, instructions, config,
                        enabled, schedule, run_as_account_id, created_by)
                    VALUES (:id, :w, :p, :n, 'manual_reminder', :i, CAST(:config AS jsonb),
                        false, CAST(:s AS jsonb), :a, :a)""")
                    .param("id", id).param("w", w).param("p", ref(projects, t.project())).param("n", t.name())
                    .param("i", t.instructions()).param("config", mapper.writeValueAsString(Map.of("historical", t)))
                    .param("s", "manual".equals(t.recurrence()) ? null : mapper.writeValueAsString(schedule))
                    .param("a", actor).update();
        }
    }

    @Transactional(readOnly = true)
    public List<JsonNode> preparations(UUID workspace) {
        access.require(workspace, Access.READER);
        return jdbc.sql("SELECT payload::text FROM historical_preparation WHERE workspace_id = :w ORDER BY id")
                .param("w", workspace).query(String.class).list().stream().map(mapper::readTree).toList();
    }
}
