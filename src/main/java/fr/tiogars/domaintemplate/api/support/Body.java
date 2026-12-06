package fr.tiogars.domaintemplate.api.support;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/**
 * Strict view of a JSON object body: unknown fields are refused, types are never coerced and absent
 * fields are distinguished from explicit nulls (PATCH semantics).
 */
public final class Body {
    private final JsonNode node;

    private Body(JsonNode node) {
        this.node = node;
    }

    public static Body of(JsonNode node, String... allowed) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return new Body(tools.jackson.databind.node.JsonNodeFactory.instance.objectNode());
        }
        if (!node.isObject()) {
            throw new ApiProblem(400, "INVALID_JSON", "Le corps doit être un objet JSON.");
        }
        Set<String> accepted = Set.of(allowed);
        for (String name : node.propertyNames()) {
            if (!accepted.contains(name)) {
                throw ApiProblem.validation(name, "UNKNOWN_FIELD", "Champ inconnu : " + name + ".");
            }
        }
        return new Body(node);
    }

    public JsonNode raw() {
        return node;
    }

    public boolean has(String name) {
        return node.has(name);
    }

    public boolean isNull(String name) {
        return node.has(name) && node.get(name).isNull();
    }

    public JsonNode get(String name) {
        return node.get(name);
    }

    /** Required (when {@code required}) or optional string; returns null if absent or explicitly null. */
    public String string(String name, int min, int max, boolean required) {
        JsonNode value = node.get(name);
        if (value == null || value.isNull()) {
            if (required) {
                throw ApiProblem.validation(name, "REQUIRED", "Champ requis : " + name + ".");
            }
            return null;
        }
        if (!value.isString()) {
            throw ApiProblem.validation(name, "TYPE", name + " doit être une chaîne.");
        }
        String text = value.stringValue().strip();
        if (text.length() < min || text.length() > max) {
            throw ApiProblem.validation(name, "LENGTH", name + " doit contenir entre " + min + " et " + max
                    + " caractères.");
        }
        return text;
    }

    public Boolean bool(String name, boolean required) {
        JsonNode value = node.get(name);
        if (value == null || value.isNull()) {
            if (required) {
                throw ApiProblem.validation(name, "REQUIRED", "Champ requis : " + name + ".");
            }
            return null;
        }
        if (!value.isBoolean()) {
            throw ApiProblem.validation(name, "TYPE", name + " doit être un booléen.");
        }
        return value.booleanValue();
    }

    public Long integer(String name, long min, long max, boolean required) {
        return integer(node, name, name, min, max, required);
    }

    public static Long integer(JsonNode parent, String name, String path, long min, long max, boolean required) {
        JsonNode value = parent.get(name);
        if (value == null || value.isNull()) {
            if (required) {
                throw ApiProblem.validation(path, "REQUIRED", "Champ requis : " + path + ".");
            }
            return null;
        }
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw ApiProblem.validation(path, "TYPE", path + " doit être un entier.");
        }
        long number = value.longValue();
        if (number < min || number > max) {
            throw ApiProblem.validation(path, "RANGE", path + " doit être compris entre " + min + " et " + max + ".");
        }
        return number;
    }

    public UUID uuid(String name, boolean required) {
        JsonNode value = node.get(name);
        if (value == null || value.isNull()) {
            if (required) {
                throw ApiProblem.validation(name, "REQUIRED", "Champ requis : " + name + ".");
            }
            return null;
        }
        return uuid(value, name);
    }

    public static UUID uuid(JsonNode value, String path) {
        if (value == null || !value.isString()) {
            throw ApiProblem.validation(path, "TYPE", path + " doit être un UUID.");
        }
        try {
            UUID id = UUID.fromString(value.stringValue());
            if (!id.toString().equals(value.stringValue().toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalArgumentException("non canonical");
            }
            return id;
        } catch (IllegalArgumentException exception) {
            throw ApiProblem.validation(path, "TYPE", path + " doit être un UUID.");
        }
    }

    public List<UUID> uuids(String name, int max) {
        JsonNode value = node.get(name);
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw ApiProblem.validation(name, "TYPE", name + " doit être un tableau.");
        }
        if (value.size() > max) {
            throw ApiProblem.validation(name, "TOO_MANY", name + " accepte au plus " + max + " éléments.");
        }
        Set<UUID> ids = new LinkedHashSet<>();
        int index = 0;
        for (JsonNode item : value.values()) {
            if (!ids.add(uuid(item, name + "[" + index + "]"))) {
                throw ApiProblem.validation(name, "DUPLICATE", name + " contient un doublon.");
            }
            index++;
        }
        return new ArrayList<>(ids);
    }

    public String choice(String name, Set<String> values, boolean required) {
        String value = string(name, 1, 64, required);
        if (value != null && !values.contains(value)) {
            throw ApiProblem.validation(name, "INVALID", name + " doit valoir " + String.join(", ", values) + ".");
        }
        return value;
    }
}
