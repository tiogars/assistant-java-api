package fr.tiogars.domaintemplate.api.support;

import java.sql.Array;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Conversions between JDBC row values and API values (jsonb, timestamptz, uuid[]). */
@Component
public class Rows {
    private final ObjectMapper mapper;

    public Rows(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    public JsonNode json(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString();
        return text == null ? null : mapper.readTree(text);
    }

    public String text(Object value) {
        return value == null ? null : mapper.writeValueAsString(value);
    }

    public static Instant instant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof OffsetDateTime dateTime) {
            return dateTime.toInstant();
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        throw new IllegalArgumentException("Unsupported temporal value " + value.getClass());
    }

    public static UUID uuid(Object value) {
        return value == null ? null : (UUID) value;
    }

    public static long number(Object value) {
        return ((Number) value).longValue();
    }

    public static List<UUID> uuids(Object value) {
        if (value == null) {
            return List.of();
        }
        try {
            Object array = value instanceof Array sqlArray ? sqlArray.getArray() : value;
            List<UUID> ids = new ArrayList<>();
            for (Object item : Arrays.asList((Object[]) array)) {
                ids.add((UUID) item);
            }
            return ids;
        } catch (SQLException exception) {
            throw new IllegalStateException("Cannot read uuid array", exception);
        }
    }

    public static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    public static Object get(Map<String, Object> row, String column) {
        return row.get(column);
    }
}
