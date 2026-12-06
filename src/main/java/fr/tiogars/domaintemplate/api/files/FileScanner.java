package fr.tiogars.domaintemplate.api.files;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;

/**
 * Minimal content scanner: the leading bytes must match the declared media type. Anything else
 * (polyglot, renamed executable, HTML/SVG uploaded as attachment) is rejected. A real anti-malware engine
 * can be chained here later without changing the state machine.
 */
public final class FileScanner {
    public static final String MEDIA_TYPE_MISMATCH = "MEDIA_TYPE_MISMATCH";

    private FileScanner() {
    }

    /** Returns the rejection code, or empty when the content is clean. */
    public static Optional<String> scan(String mediaType, byte[] content) {
        return matches(mediaType, content) ? Optional.empty() : Optional.of(MEDIA_TYPE_MISMATCH);
    }

    static boolean matches(String mediaType, byte[] content) {
        return switch (mediaType) {
            case "image/jpeg" -> startsWith(content, 0, 0xFF, 0xD8, 0xFF);
            case "image/png" -> startsWith(content, 0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A);
            case "image/webp" -> ascii(content, 0, "RIFF") && ascii(content, 8, "WEBP");
            case "application/pdf" -> ascii(content, 0, "%PDF-");
            case "video/mp4", "audio/mp4" -> ascii(content, 4, "ftyp");
            case "video/webm", "audio/webm" -> startsWith(content, 0, 0x1A, 0x45, 0xDF, 0xA3);
            case "audio/ogg" -> ascii(content, 0, "OggS");
            default -> false;
        };
    }

    private static boolean ascii(byte[] content, int offset, String expected) {
        byte[] bytes = expected.getBytes(StandardCharsets.US_ASCII);
        return content.length >= offset + bytes.length
                && Arrays.equals(content, offset, offset + bytes.length, bytes, 0, bytes.length);
    }

    private static boolean startsWith(byte[] content, int offset, int... expected) {
        if (content.length < offset + expected.length) {
            return false;
        }
        for (int index = 0; index < expected.length; index++) {
            if ((content[offset + index] & 0xFF) != expected[index]) {
                return false;
            }
        }
        return true;
    }
}
