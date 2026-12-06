package fr.tiogars.domaintemplate.api.tasks;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import fr.tiogars.domaintemplate.api.support.ApiProblem;
import tools.jackson.databind.JsonNode;

/**
 * Daily/weekly recurrences at an IANA local time (RG-11): a nonexistent local time (DST gap) fires at the
 * next valid instant, a repeated local time (DST overlap) fires only at its first occurrence.
 */
public final class ScheduleCalculator {
    private static final Set<String> FIELDS = Set.of("frequency", "weekdays", "local_time", "timezone", "enabled");
    private static final String PREFIX = "schedule.";

    private ScheduleCalculator() {
    }

    /** Validated recurrence; {@code weekdays} are ISO days 1 (Monday) to 7, empty for daily. */
    public record Schedule(String frequency, Set<Integer> weekdays, LocalTime localTime, ZoneId zone,
            boolean enabled) {

        public boolean matches(LocalDate date) {
            return "daily".equals(frequency) || weekdays.contains(date.getDayOfWeek().getValue());
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("frequency", frequency);
            map.put("weekdays", List.copyOf(weekdays));
            map.put("local_time", localTime.toString());
            map.put("timezone", zone.getId());
            map.put("enabled", enabled);
            return map;
        }
    }

    /** Validates an API schedule object (unknown fields refused, IANA zone required). */
    public static Schedule parse(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw ApiProblem.validation("schedule", "TYPE", "schedule doit être un objet ou null.");
        }
        for (String name : node.propertyNames()) {
            if (!FIELDS.contains(name)) {
                throw ApiProblem.validation(PREFIX + name, "UNKNOWN_FIELD", "Champ inconnu : " + name + ".");
            }
        }
        String frequency = text(node, "frequency");
        if (!"daily".equals(frequency) && !"weekly".equals(frequency)) {
            throw ApiProblem.validation(PREFIX + "frequency", "INVALID", "frequency doit valoir daily ou weekly.");
        }
        Set<Integer> weekdays = weekdays(node.get("weekdays"));
        if ("weekly".equals(frequency) && weekdays.isEmpty()) {
            throw ApiProblem.validation(PREFIX + "weekdays", "REQUIRED", "Au moins un jour est requis.");
        }
        if ("daily".equals(frequency) && !weekdays.isEmpty()) {
            throw ApiProblem.validation(PREFIX + "weekdays", "INVALID", "Pas de jours pour une tâche quotidienne.");
        }
        String time = text(node, "local_time");
        if (!time.matches("([01]\\d|2[0-3]):[0-5]\\d")) {
            throw ApiProblem.validation(PREFIX + "local_time", "INVALID", "local_time doit être au format HH:mm.");
        }
        String zone = text(node, "timezone");
        if (!ZoneId.getAvailableZoneIds().contains(zone)) {
            throw ApiProblem.validation(PREFIX + "timezone", "INVALID", "Fuseau horaire IANA inconnu.");
        }
        JsonNode enabled = node.get("enabled");
        if (enabled != null && !enabled.isNull() && !enabled.isBoolean()) {
            throw ApiProblem.validation(PREFIX + "enabled", "TYPE", "enabled doit être un booléen.");
        }
        return new Schedule(frequency, weekdays, LocalTime.parse(time), ZoneId.of(zone),
                enabled == null || enabled.isNull() || enabled.booleanValue());
    }

    /** Reads a schedule previously stored by {@link Schedule#toMap()}; null when absent. */
    public static Schedule stored(JsonNode node) {
        return node == null || node.isNull() ? null : parse(node);
    }

    /** First occurrence strictly after {@code after}. */
    public static Instant next(Schedule schedule, Instant after) {
        LocalDate date = after.atZone(schedule.zone()).toLocalDate().minusDays(1);
        for (int day = 0; day < 16; day++) {
            LocalDate candidate = date.plusDays(day);
            if (schedule.matches(candidate)) {
                Instant at = resolve(candidate, schedule.localTime(), schedule.zone());
                if (at.isAfter(after)) {
                    return at;
                }
            }
        }
        throw new IllegalStateException("No occurrence within 16 days");
    }

    /** Occurrences in ]{@code after}, {@code until}], at most {@code max} (the most recent ones are kept). */
    public static List<Instant> between(Schedule schedule, Instant after, Instant until, int max) {
        List<Instant> found = new ArrayList<>();
        Instant cursor = after;
        Instant start = until.minus(Duration.ofDays(7L * max + 8));
        if (cursor.isBefore(start)) {
            cursor = start;
        }
        Instant next = next(schedule, cursor);
        while (!next.isAfter(until)) {
            found.add(next);
            next = next(schedule, next);
        }
        return found.size() > max ? found.subList(found.size() - max, found.size()) : found;
    }

    /** Local date + time to instant: gap → end of the transition, overlap → earlier offset. */
    public static Instant resolve(LocalDate date, LocalTime time, ZoneId zone) {
        LocalDateTime local = LocalDateTime.of(date, time);
        ZoneRules rules = zone.getRules();
        if (rules.getValidOffsets(local).isEmpty()) {
            return rules.getTransition(local).getInstant();
        }
        return ZonedDateTime.ofLocal(local, zone, null).withEarlierOffsetAtOverlap().toInstant();
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || !value.isString()) {
            throw ApiProblem.validation(PREFIX + name, "REQUIRED", "Champ requis : " + name + ".");
        }
        return value.stringValue();
    }

    private static Set<Integer> weekdays(JsonNode value) {
        Set<Integer> days = new TreeSet<>();
        if (value == null || value.isNull()) {
            return days;
        }
        if (!value.isArray()) {
            throw ApiProblem.validation(PREFIX + "weekdays", "TYPE", "weekdays doit être un tableau.");
        }
        for (JsonNode day : value.values()) {
            if (!day.isIntegralNumber() || day.intValue() < DayOfWeek.MONDAY.getValue()
                    || day.intValue() > DayOfWeek.SUNDAY.getValue() || !days.add(day.intValue())) {
                throw ApiProblem.validation(PREFIX + "weekdays", "INVALID", "Jours ISO 1 à 7 uniques attendus.");
            }
        }
        return days;
    }
}
