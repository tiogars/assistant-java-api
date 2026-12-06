package fr.tiogars.domaintemplate.api.tasks;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

/** DST handling of the schedule calculator (Europe/Paris). */
class ScheduleCalculatorTest {
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    @Test
    void gapMovesToTheTransitionAndOverlapUsesTheFirstOccurrence() {
        assertEquals(Instant.parse("2027-03-28T01:00:00Z"),
                ScheduleCalculator.resolve(LocalDate.of(2027, 3, 28), LocalTime.of(2, 30), PARIS));
        assertEquals(Instant.parse("2027-10-31T00:30:00Z"),
                ScheduleCalculator.resolve(LocalDate.of(2027, 10, 31), LocalTime.of(2, 30), PARIS));
    }

    @Test
    void weeklyOccurrencesFollowLocalTime() {
        ScheduleCalculator.Schedule schedule = ScheduleCalculator.parse(new ObjectMapper().readTree("""
                {"frequency":"weekly","weekdays":[7],"local_time":"08:00","timezone":"Europe/Paris"}"""));
        Instant first = ScheduleCalculator.next(schedule, Instant.parse("2027-03-20T12:00:00Z"));
        assertEquals(Instant.parse("2027-03-21T07:00:00Z"), first);
        assertEquals(List.of(Instant.parse("2027-03-28T06:00:00Z"), Instant.parse("2027-04-04T06:00:00Z")),
                ScheduleCalculator.between(schedule, first, Instant.parse("2027-04-05T00:00:00Z"), 5));
    }
}
