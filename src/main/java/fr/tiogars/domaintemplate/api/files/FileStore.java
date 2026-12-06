package fr.tiogars.domaintemplate.api.files;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Cursors;
import fr.tiogars.domaintemplate.api.support.Rows;

/**
 * Workspace files (RG-14): declaration with quota reservation, signed 5-minute upload, completion with size
 * check, SHA-256 and content scan, private proxied download and trash. Bytes live in {@code file_content}.
 */
@Service
public class FileStore {
    public static final long MIB = 1024L * 1024L;
    public static final long MAX_FILE = 25 * MIB;
    public static final long MAX_VIDEO = 100 * MIB;
    public static final long MAX_VOICE = 10 * MIB;
    public static final Duration UPLOAD_WINDOW = Duration.ofMinutes(5);
    public static final Duration TEMPORARY = Duration.ofHours(24);
    public static final String CLEAN = "clean";
    public static final String VOICE = "voice";
    public static final String ATTACHMENT = "attachment";
    public static final Map<String, Set<String>> TYPES = Map.of(
            ATTACHMENT, Set.of("image/jpeg", "image/png", "image/webp", "application/pdf", "video/mp4",
                    "video/webm"),
            VOICE, Set.of("audio/webm", "audio/mp4", "audio/ogg"));
    static final String COLUMNS = """
            id, workspace_id, account_id, name, media_type, size_bytes, purpose, state, sha256, scan_result_code,
            upload_token_hash, upload_expires_at, expires_at, deleted_at, created_at, updated_at""";
    private static final String PENDING = "pending_upload";
    private static final String QUOTA = "QUOTA_EXCEEDED";

    private final JdbcClient jdbc;
    private final UploadTokens tokens;
    private final Audit audit;
    private final Cursors cursors;

    public FileStore(JdbcClient jdbc, UploadTokens tokens, Audit audit, Cursors cursors) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.audit = audit;
        this.cursors = cursors;
    }

    /** Declared upload (name, media type, size, purpose) waiting for its bytes. */
    public record Declaration(String name, String mediaType, long sizeBytes, String purpose) {
    }

    /** Declares the file, reserves its quota and returns {file, upload_url, expires_at}. */
    @Transactional
    public Map<String, Object> declare(UUID workspaceId, Access.Actor actor, Declaration declaration) {
        Set<String> allowed = TYPES.get(declaration.purpose());
        if (!allowed.contains(declaration.mediaType())) {
            throw new ApiProblem(415, "UNSUPPORTED_MEDIA_TYPE", "Type de fichier non autorisé pour cet usage.");
        }
        long max = maxSize(declaration.purpose(), declaration.mediaType());
        if (declaration.sizeBytes() > max) {
            throw new ApiProblem(413, "PAYLOAD_TOO_LARGE", "Fichier trop volumineux (" + max / MIB
                    + " Mio maximum).").with("max_bytes", max);
        }
        reserve(workspaceId, declaration.sizeBytes());
        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        Instant uploadExpires = now.plus(UPLOAD_WINDOW);
        String token = tokens.issue(id, uploadExpires);
        jdbc.sql("""
                INSERT INTO file (id, workspace_id, account_id, name, media_type, size_bytes, purpose, state,
                    upload_token_hash, upload_expires_at, expires_at)
                VALUES (:id, :w, :a, :name, :type, :size, :purpose, 'pending_upload', :hash, :upload, :expires)""")
                .param("id", id).param("w", workspaceId).param("a", actor.accountId())
                .param("name", declaration.name()).param("type", declaration.mediaType())
                .param("size", declaration.sizeBytes()).param("purpose", declaration.purpose())
                .param("hash", UploadTokens.hash(token)).param("upload", Rows.timestamp(uploadExpires))
                .param("expires", Rows.timestamp(now.plus(TEMPORARY))).update();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("file", view(load(workspaceId, id, actor), actor));
        result.put("upload_url", "/api/v1/workspaces/" + workspaceId + "/files/" + id + "/upload?token=" + token);
        result.put("expires_at", uploadExpires);
        return result;
    }

    public static long maxSize(String purpose, String mediaType) {
        if (VOICE.equals(purpose)) {
            return MAX_VOICE;
        }
        return mediaType.startsWith("video/") ? MAX_VIDEO : MAX_FILE;
    }

    /** Stores the raw bytes of a pending upload (repeatable until completion). */
    @Transactional
    public void upload(UUID workspaceId, UUID fileId, Access.Actor actor, String token, long contentLength,
            InputStream body) throws IOException {
        Map<String, Object> row = lock(workspaceId, fileId, actor);
        Instant now = Instant.now();
        Instant uploadExpires = Rows.instant(row.get("upload_expires_at"));
        if (!actor.accountId().equals(row.get("account_id")) || !tokens.valid(fileId, token, now)
                || row.get("upload_token_hash") == null
                || !UploadTokens.hash(token).equals(row.get("upload_token_hash"))
                || uploadExpires == null || now.isAfter(uploadExpires)) {
            throw new ApiProblem(403, "UPLOAD_TOKEN_INVALID", "Lien de transfert invalide ou expiré.");
        }
        if (!PENDING.equals(row.get("state"))) {
            throw ApiProblem.invalidState("Ce fichier a déjà été transféré.");
        }
        long declared = Rows.number(row.get("size_bytes"));
        if (contentLength > declared) {
            throw tooLarge();
        }
        byte[] content = body.readNBytes((int) declared + 1);
        if (content.length > declared) {
            throw tooLarge();
        }
        jdbc.sql("""
                INSERT INTO file_content (file_id, content) VALUES (:id, :c)
                ON CONFLICT (file_id) DO UPDATE SET content = EXCLUDED.content""")
                .param("id", fileId).param("c", content).update();
        jdbc.sql("UPDATE file SET updated_at = now() WHERE id = :id").param("id", fileId).update();
    }

    /** Verifies size, hashes and scans the uploaded bytes; repeated calls return the same metadata. */
    @Transactional
    public Map<String, Object> complete(UUID workspaceId, UUID fileId, Access.Actor actor) {
        Map<String, Object> row = lock(workspaceId, fileId, actor);
        if (!PENDING.equals(row.get("state"))) {
            return view(row, actor);
        }
        byte[] content = content(fileId).orElseThrow(() -> ApiProblem.invalidState(
                "Aucun contenu n'a été transféré pour ce fichier."));
        long declared = Rows.number(row.get("size_bytes"));
        if (content.length != declared) {
            throw ApiProblem.validation("size_bytes", "SIZE_MISMATCH", "La taille transférée (" + content.length
                    + " octets) ne correspond pas à la taille déclarée.");
        }
        jdbc.sql("UPDATE file SET state = 'scanning', sha256 = :sha, upload_token_hash = NULL, updated_at = now() "
                + "WHERE id = :id").param("sha", UploadTokens.sha256(content)).param("id", fileId).update();
        Optional<String> rejection = FileScanner.scan((String) row.get("media_type"), content);
        jdbc.sql("UPDATE workspace SET storage_reserved_bytes = GREATEST(storage_reserved_bytes - :n, 0), "
                + "storage_used_bytes = storage_used_bytes + :used WHERE id = :w")
                .param("n", declared).param("used", rejection.isPresent() ? 0 : declared).param("w", workspaceId)
                .update();
        if (rejection.isPresent()) {
            jdbc.sql("DELETE FROM file_content WHERE file_id = :id").param("id", fileId).update();
            jdbc.sql("UPDATE file SET state = 'rejected', scan_result_code = :code, updated_at = now() "
                    + "WHERE id = :id").param("code", rejection.get()).param("id", fileId).update();
        } else {
            boolean voice = VOICE.equals(row.get("purpose"));
            jdbc.sql("UPDATE file SET state = 'clean', expires_at = :expires, updated_at = now() WHERE id = :id")
                    .param("expires", voice ? Rows.timestamp(Instant.now().plus(TEMPORARY)) : null)
                    .param("id", fileId).update();
        }
        audit.record(workspaceId, actor.accountId(), "file.scanned", "file", fileId,
                Map.of("outcome", rejection.isPresent() ? "rejected" : CLEAN));
        return view(load(workspaceId, fileId, actor), actor);
    }

    /** Stores a server generated file (artifact or export), already clean, counted in the workspace quota. */
    @Transactional
    public UUID storeGenerated(UUID workspaceId, UUID accountId, String name, String mediaType, byte[] content,
            String purpose, Instant expiresAt) {
        int updated = jdbc.sql("""
                UPDATE workspace SET storage_used_bytes = storage_used_bytes + :n
                WHERE id = :w AND storage_used_bytes + storage_reserved_bytes + :n <= storage_limit_bytes""")
                .param("n", content.length).param("w", workspaceId).update();
        if (updated == 0) {
            throw quotaExceeded();
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO file (id, workspace_id, account_id, name, media_type, size_bytes, purpose, state, sha256,
                    expires_at)
                VALUES (:id, :w, :a, :name, :type, :size, :purpose, 'clean', :sha, :expires)""")
                .param("id", id).param("w", workspaceId).param("a", accountId).param("name", name)
                .param("type", mediaType).param("size", Math.max(1, content.length)).param("purpose", purpose)
                .param("sha", UploadTokens.sha256(content)).param("expires", Rows.timestamp(expiresAt)).update();
        jdbc.sql("INSERT INTO file_content (file_id, content) VALUES (:id, :c)").param("id", id)
                .param("c", content).update();
        return id;
    }

    /** Moves the file to the trash unless a live note or message references it (409 FILE_IN_USE). */
    @Transactional
    public void delete(UUID workspaceId, UUID fileId, Access.Actor actor) {
        Map<String, Object> row = lock(workspaceId, fileId, actor);
        Long references = jdbc.sql("""
                SELECT (SELECT count(*) FROM note_file nf JOIN note n ON n.id = nf.note_id
                        WHERE nf.workspace_id = :w AND nf.file_id = :f AND n.deleted_at IS NULL)
                     + (SELECT count(*) FROM message_file mf JOIN message m ON m.id = mf.message_id
                        JOIN conversation c ON c.id = m.conversation_id
                        WHERE mf.workspace_id = :w AND mf.file_id = :f AND c.deleted_at IS NULL)
                     + (SELECT count(*) FROM artifact a WHERE a.workspace_id = :w AND a.file_id = :f)""")
                .param("w", workspaceId).param("f", fileId).query(Long.class).single();
        if (references > 0) {
            throw new ApiProblem(409, "FILE_IN_USE", "Ce fichier est encore utilisé par une note ou un message.");
        }
        if (PENDING.equals(row.get("state"))) {
            releaseReservation(workspaceId, Rows.number(row.get("size_bytes")));
        }
        jdbc.sql("UPDATE file SET deleted_at = now(), upload_token_hash = NULL, updated_at = now() WHERE id = :id")
                .param("id", fileId).update();
        audit.record(workspaceId, actor.accountId(), "file.deleted", "file", fileId, Map.of());
    }

    /** Physically removes a file (content, row) and gives its storage back. */
    @Transactional
    public void purge(UUID workspaceId, UUID fileId) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT state, size_bytes, deleted_at FROM file "
                + "WHERE id = :id AND workspace_id = :w FOR UPDATE").param("id", fileId).param("w", workspaceId)
                .query().listOfRows();
        if (rows.isEmpty()) {
            return;
        }
        long size = Rows.number(rows.get(0).get("size_bytes"));
        String state = (String) rows.get(0).get("state");
        if (PENDING.equals(state) && rows.get(0).get("deleted_at") == null) {
            releaseReservation(workspaceId, size);
        } else if (CLEAN.equals(state)) {
            jdbc.sql("UPDATE workspace SET storage_used_bytes = GREATEST(storage_used_bytes - :n, 0) WHERE id = :w")
                    .param("n", size).param("w", workspaceId).update();
        }
        jdbc.sql("DELETE FROM file WHERE id = :id").param("id", fileId).update();
    }

    public Map<String, Object> list(UUID workspaceId, Access.Actor actor, String purpose, String state,
            Integer limit, String cursor) {
        int size = Cursors.limit(limit);
        String scope = "files|" + workspaceId + "|" + purpose + "|" + state;
        Cursors.Position position = cursors.decode(cursor, scope);
        List<Map<String, Object>> rows = jdbc.sql("SELECT " + COLUMNS + """
                 FROM file WHERE workspace_id = :w AND deleted_at IS NULL
                  AND (purpose <> 'voice' OR account_id = :a)
                  AND (CAST(:purpose AS varchar) IS NULL OR purpose = :purpose)
                  AND (CAST(:state AS varchar) IS NULL OR state = :state)
                  AND (CAST(:ca AS timestamptz) IS NULL OR (created_at, id) < (CAST(:ca AS timestamptz), :cid))
                ORDER BY created_at DESC, id DESC LIMIT :n""")
                .param("w", workspaceId).param("a", actor.accountId()).param("purpose", purpose)
                .param("state", state).param("ca", Rows.timestamp(position.createdAt()))
                .param("cid", position.id()).param("n", size + 1).query().listOfRows();
        return cursors.page(rows, size, scope, row -> view(row, actor));
    }

    /** Live file visible to the actor (voice files are private to their author), else 404. */
    public Map<String, Object> load(UUID workspaceId, UUID fileId, Access.Actor actor) {
        return find(workspaceId, fileId, actor, "");
    }

    private Map<String, Object> lock(UUID workspaceId, UUID fileId, Access.Actor actor) {
        return find(workspaceId, fileId, actor, " FOR UPDATE");
    }

    private Map<String, Object> find(UUID workspaceId, UUID fileId, Access.Actor actor, String suffix) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT " + COLUMNS
                + " FROM file WHERE id = :id AND workspace_id = :w AND deleted_at IS NULL" + suffix)
                .param("id", fileId).param("w", workspaceId).query().listOfRows();
        if (rows.isEmpty() || VOICE.equals(rows.get(0).get("purpose"))
                && !actor.accountId().equals(rows.get(0).get("account_id"))) {
            throw ApiProblem.notFound();
        }
        return rows.get(0);
    }

    public Optional<byte[]> content(UUID fileId) {
        return jdbc.sql("SELECT content FROM file_content WHERE file_id = :id").param("id", fileId)
                .query((rs, index) -> rs.getBytes(1)).optional();
    }

    /** Bytes of a clean, non expired file (409 INVALID_STATE otherwise). */
    public byte[] cleanContent(Map<String, Object> row) {
        if (!CLEAN.equals(row.get("state"))) {
            throw ApiProblem.invalidState("Ce fichier n'est pas disponible (état " + row.get("state") + ").");
        }
        Instant expires = Rows.instant(row.get("expires_at"));
        if (expires != null && expires.isBefore(Instant.now())) {
            throw new ApiProblem(410, "EXPIRED", "Ce fichier a expiré.");
        }
        return content((UUID) row.get("id")).orElseThrow(() -> new ApiProblem(410, "EXPIRED",
                "Ce fichier a été purgé."));
    }

    public Map<String, Object> view(Map<String, Object> row, Access.Actor actor) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("workspace_id", row.get("workspace_id"));
        view.put("name", row.get("name"));
        view.put("media_type", row.get("media_type"));
        view.put("size_bytes", row.get("size_bytes"));
        view.put("state", row.get("state"));
        view.put("purpose", row.get("purpose"));
        view.put("sha256", row.get("sha256"));
        view.put("scan_result_code", row.get("scan_result_code"));
        view.put("expires_at", Rows.instant(row.get("expires_at")));
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("updated_at", Rows.instant(row.get("updated_at")));
        boolean editor = actor.role() == null || actor.atLeast(Access.EDITOR);
        view.put("capabilities", Map.of("download", CLEAN.equals(row.get("state")),
                "complete", editor && PENDING.equals(row.get("state")),
                "delete", editor));
        return view;
    }

    private void reserve(UUID workspaceId, long size) {
        int updated = jdbc.sql("""
                UPDATE workspace SET storage_reserved_bytes = storage_reserved_bytes + :n
                WHERE id = :w AND storage_used_bytes + storage_reserved_bytes + :n <= storage_limit_bytes""")
                .param("n", size).param("w", workspaceId).update();
        if (updated == 0) {
            throw quotaExceeded();
        }
    }

    private void releaseReservation(UUID workspaceId, long size) {
        jdbc.sql("UPDATE workspace SET storage_reserved_bytes = GREATEST(storage_reserved_bytes - :n, 0) "
                + "WHERE id = :w").param("n", size).param("w", workspaceId).update();
    }

    public static ApiProblem quotaExceeded() {
        return new ApiProblem(409, QUOTA, "Quota de stockage de l'espace atteint (1 Gio).");
    }

    private static ApiProblem tooLarge() {
        return new ApiProblem(413, "PAYLOAD_TOO_LARGE", "Le contenu dépasse la taille déclarée.");
    }
}
