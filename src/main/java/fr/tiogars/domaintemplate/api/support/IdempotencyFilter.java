package fr.tiogars.domaintemplate.api.support;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Enforces {@code Idempotency-Key} on creations and POST commands: same key and body within 24 h replays
 * the stored response after re-checking current rights; a different body returns 409 IDEMPOTENCY_CONFLICT.
 * Failed attempts (non 2xx) are forgotten so that they can be retried with the same key.
 */
public class IdempotencyFilter extends OncePerRequestFilter {
    private static final int MAX_BODY = 1024 * 1024;
    private static final Pattern WORKSPACE = Pattern.compile("^/api/v1/workspaces/([0-9a-fA-F-]{36})(/.*)?$");
    private static final List<String> PREFIXES = List.of("/api/v1/workspaces", "/api/v1/me/privacy-requests",
            "/api/v1/invitations/");

    private final ObjectProvider<JdbcClient> jdbcProvider;
    private final ObjectProvider<Access> accessProvider;
    private final Problems problems;
    private JdbcClient jdbc;
    private Access access;

    public IdempotencyFilter(ObjectProvider<JdbcClient> jdbc, ObjectProvider<Access> access, Problems problems) {
        this.jdbcProvider = jdbc;
        this.accessProvider = access;
        this.problems = problems;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (!"POST".equals(request.getMethod()) || PREFIXES.stream().noneMatch(path::startsWith)
                || Access.username().isEmpty()) {
            return true;
        }
        jdbc = jdbcProvider.getIfAvailable();
        access = accessProvider.getIfAvailable();
        return jdbc == null || access == null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String key = request.getHeader("Idempotency-Key");
        if (key == null || key.isBlank() || key.length() > 200) {
            problems.write(request, response, 428, "PRECONDITION_REQUIRED",
                    "L'en-tête Idempotency-Key (1 à 200 caractères) est requis.");
            return;
        }
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            problems.write(request, response, 413, "PAYLOAD_TOO_LARGE", "Corps de requête trop volumineux.");
            return;
        }
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String route = "POST " + path;
        UUID accountId = access.account().accountId();
        String keyHash = sha256(key.getBytes(StandardCharsets.UTF_8));
        String requestHash = sha256(body);
        jdbc.sql("DELETE FROM idempotency_record WHERE account_id = :a AND route = :r AND key_hash = :k "
                + "AND expires_at < now()").param("a", accountId).param("r", route).param("k", keyHash).update();
        UUID recordId = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO idempotency_record (id, account_id, route, key_hash, request_hash, status, expires_at)
                VALUES (:id, :a, :r, :k, :h, 'in_progress', :expires) ON CONFLICT DO NOTHING""")
                .param("id", recordId).param("a", accountId).param("r", route).param("k", keyHash)
                .param("h", requestHash).param("expires", Rows.timestamp(Instant.now().plus(24, ChronoUnit.HOURS)))
                .update();
        if (inserted == 0) {
            replay(request, response, accountId, route, keyHash, requestHash, path);
            return;
        }
        ContentCachingResponseWrapper wrapper = new ContentCachingResponseWrapper(response);
        boolean stored = false;
        try {
            chain.doFilter(new CachedBodyRequest(request, body), wrapper);
            int status = wrapper.getStatus();
            if (status >= 200 && status < 300) {
                jdbc.sql("""
                        UPDATE idempotency_record SET status = 'completed', response_status = :s,
                            response_location = :l, response_content_type = :t, response_body = :b,
                            response_etag = :etag WHERE id = :id""")
                        .param("s", status).param("l", wrapper.getHeader("Location"))
                        .param("t", wrapper.getContentType()).param("b", wrapper.getContentAsByteArray())
                        .param("etag", wrapper.getHeader("ETag"))
                        .param("id", recordId).update();
                stored = true;
            }
        } finally {
            if (!stored) {
                jdbc.sql("DELETE FROM idempotency_record WHERE id = :id").param("id", recordId).update();
            }
            wrapper.copyBodyToResponse();
        }
    }

    private void replay(HttpServletRequest request, HttpServletResponse response, UUID accountId, String route,
            String keyHash, String requestHash, String path) throws IOException {
        List<Map<String, Object>> rows = jdbc.sql("""
                SELECT request_hash, status, response_status, response_location, response_content_type, response_body,
                       response_etag
                FROM idempotency_record WHERE account_id = :a AND route = :r AND key_hash = :k""")
                .param("a", accountId).param("r", route).param("k", keyHash).query().listOfRows();
        if (rows.isEmpty()) {
            problems.write(request, response, 409, "INVALID_STATE", "Requête concurrente ; réessayez.");
            return;
        }
        Map<String, Object> row = rows.get(0);
        if (!requestHash.equals(row.get("request_hash"))) {
            problems.write(request, response, 409, "IDEMPOTENCY_CONFLICT",
                    "Cette clé d'idempotence a déjà été utilisée avec un autre corps.");
            return;
        }
        if (!"completed".equals(row.get("status"))) {
            problems.write(request, response, 409, "INVALID_STATE", "La requête d'origine est encore en cours.");
            return;
        }
        Matcher matcher = WORKSPACE.matcher(path);
        if (matcher.matches()) {
            try {
                access.require(UUID.fromString(matcher.group(1)), Access.READER);
            } catch (ApiProblem problem) {
                problems.write(request, response, problem.status(), problem.code(), problem.getMessage());
                return;
            } catch (IllegalArgumentException exception) {
                problems.write(request, response, 404, "NOT_FOUND", "Ressource introuvable.");
                return;
            }
        }
        response.setStatus(((Number) row.get("response_status")).intValue());
        response.setHeader("Idempotent-Replayed", "true");
        if (row.get("response_etag") != null) {
            response.setHeader("ETag", (String) row.get("response_etag"));
        }
        if (row.get("response_location") != null) {
            response.setHeader("Location", (String) row.get("response_location"));
        }
        if (row.get("response_content_type") != null) {
            response.setContentType((String) row.get("response_content_type"));
        }
        byte[] stored = (byte[]) row.get("response_body");
        if (stored != null) {
            response.getOutputStream().write(stored);
        }
    }

    static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    /** Replays the already consumed body to the controllers. */
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() throws IOException {
                    return input.read();
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    return input.read(buffer, offset, length);
                }

                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("Synchronous body only");
                }
            };
        }

        @Override
        public java.io.BufferedReader getReader() {
            return new java.io.BufferedReader(new java.io.InputStreamReader(getInputStream(),
                    StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
