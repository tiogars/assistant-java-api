package fr.tiogars.domaintemplate.api.files;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Private download responses: never sniffed, sandboxed (no script even for generated SVG/HTML), not
 * cached, inline only for passive media types.
 */
public final class Downloads {
    private static final Set<String> INLINE = Set.of("image/jpeg", "image/png", "image/webp", "application/pdf",
            "video/mp4", "video/webm", "audio/webm", "audio/mp4", "audio/ogg");

    private Downloads() {
    }

    public static ResponseEntity<byte[]> of(String name, String mediaType, byte[] content) {
        ContentDisposition disposition = (INLINE.contains(mediaType) ? ContentDisposition.inline()
                : ContentDisposition.attachment()).filename(name, StandardCharsets.UTF_8).build();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(mediaType))
                .contentLength(content.length)
                .cacheControl(CacheControl.noStore().cachePrivate())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "sandbox; default-src 'none'; style-src 'unsafe-inline'")
                .header("Cross-Origin-Resource-Policy", "same-origin")
                .body(content);
    }
}
