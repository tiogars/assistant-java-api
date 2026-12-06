package fr.tiogars.domaintemplate.api.content;

import java.net.URI;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Body;
import tools.jackson.databind.JsonNode;

/** Closed block schema of a note (docs: conception/donnees/projets-notes) and RG-04 limits. */
public final class NoteBlocks {
    public static final int MAX_BLOCKS = 500;
    public static final int MAX_BODY = 100_000;
    public static final int MAX_CHECKLIST_ITEMS = 200;
    public static final int MAX_URL = 2048;
    private static final String TEXT = "text";
    private static final String ITEMS = "items";
    private static final String FILE_ID = "file_id";
    private static final Map<String, Set<String>> FIELDS = Map.of(
            TEXT, Set.of("id", "type", TEXT),
            "checklist", Set.of("id", "type", ITEMS),
            "image", Set.of("id", "type", FILE_ID, "alt"),
            "link", Set.of("id", "type", "url", "label"),
            "video", Set.of("id", "type", FILE_ID, "caption"));

    private NoteBlocks() {
    }

    /** Result of a validation: plain text used for search and referenced file ids. */
    public record Validated(String plainText, Set<UUID> fileIds) {
    }

    /** Validates {@code blocks} (path prefix used in error paths) and returns its plain text and files. */
    public static Validated validate(JsonNode blocks, String path) {
        if (blocks == null || !blocks.isArray()) {
            throw ApiProblem.validation(path, "TYPE", "Les blocs doivent être un tableau.");
        }
        if (blocks.size() > MAX_BLOCKS) {
            throw ApiProblem.validation(path, "TOO_MANY", "500 blocs maximum.");
        }
        StringBuilder text = new StringBuilder();
        Set<UUID> ids = new HashSet<>();
        Set<UUID> files = new LinkedHashSet<>();
        int index = 0;
        for (JsonNode block : blocks.values()) {
            String at = path + "[" + index++ + "]";
            if (!block.isObject()) {
                throw ApiProblem.validation(at, "TYPE", "Un bloc doit être un objet.");
            }
            String type = block.path("type").isString() ? block.get("type").stringValue() : "";
            Set<String> allowed = FIELDS.get(type);
            if (allowed == null) {
                throw ApiProblem.validation(at + ".type", "INVALID", "Type de bloc inconnu.");
            }
            for (String name : block.propertyNames()) {
                if (!allowed.contains(name)) {
                    throw ApiProblem.validation(at + "." + name, "UNKNOWN_FIELD", "Champ de bloc inconnu.");
                }
            }
            if (!ids.add(Body.uuid(block.get("id"), at + ".id"))) {
                throw ApiProblem.validation(at + ".id", "DUPLICATE", "Identifiant de bloc dupliqué.");
            }
            switch (type) {
                case TEXT -> text.append(string(block, TEXT, at, MAX_BODY, true)).append('\n');
                case "checklist" -> checklist(block, at, text);
                case "link" -> link(block, at, text);
                default -> {
                    files.add(Body.uuid(block.get(FILE_ID), at + "." + FILE_ID));
                    String label = "image".equals(type) ? "alt" : "caption";
                    text.append(string(block, label, at, 1000, false)).append('\n');
                }
            }
        }
        if (text.length() > MAX_BODY) {
            throw ApiProblem.validation(path, "TOO_LONG", "Le corps dépasse 100 000 caractères.");
        }
        return new Validated(text.toString().strip(), files);
    }

    private static void checklist(JsonNode block, String at, StringBuilder text) {
        JsonNode items = block.get(ITEMS);
        if (items == null || !items.isArray() || items.size() > MAX_CHECKLIST_ITEMS) {
            throw ApiProblem.validation(at + "." + ITEMS, "INVALID", "items : tableau de 200 éléments maximum.");
        }
        Set<UUID> itemIds = new HashSet<>();
        int index = 0;
        for (JsonNode item : items.values()) {
            String itemPath = at + "." + ITEMS + "[" + index++ + "]";
            if (!item.isObject()) {
                throw ApiProblem.validation(itemPath, "TYPE", "Un élément doit être un objet.");
            }
            for (String name : item.propertyNames()) {
                if (!Set.of("id", TEXT, "checked").contains(name)) {
                    throw ApiProblem.validation(itemPath + "." + name, "UNKNOWN_FIELD", "Champ inconnu.");
                }
            }
            if (!itemIds.add(Body.uuid(item.get("id"), itemPath + ".id"))) {
                throw ApiProblem.validation(itemPath + ".id", "DUPLICATE", "Identifiant d'élément dupliqué.");
            }
            if (item.get("checked") == null || !item.get("checked").isBoolean()) {
                throw ApiProblem.validation(itemPath + ".checked", "TYPE", "checked doit être un booléen.");
            }
            text.append(string(item, TEXT, itemPath, 2000, true)).append('\n');
        }
    }

    private static void link(JsonNode block, String at, StringBuilder text) {
        String url = string(block, "url", at, MAX_URL, true);
        try {
            URI uri = new URI(url);
            if (!"https".equals(uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT))
                    || uri.getHost() == null) {
                throw ApiProblem.validation(at + ".url", "SCHEME", "Seules les URL HTTPS sont acceptées.");
            }
        } catch (java.net.URISyntaxException exception) {
            throw ApiProblem.validation(at + ".url", "INVALID", "URL invalide.");
        }
        text.append(string(block, "label", at, 500, false)).append('\n');
    }

    private static String string(JsonNode node, String name, String at, int max, boolean required) {
        JsonNode value = node.get(name);
        if (value == null || value.isNull()) {
            if (required) {
                throw ApiProblem.validation(at + "." + name, "REQUIRED", "Champ requis.");
            }
            return "";
        }
        if (!value.isString() || value.stringValue().length() > max) {
            throw ApiProblem.validation(at + "." + name, "INVALID", name + " : chaîne de " + max
                    + " caractères maximum.");
        }
        return value.stringValue();
    }
}
