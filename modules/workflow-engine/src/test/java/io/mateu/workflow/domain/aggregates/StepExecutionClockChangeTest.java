package io.mateu.workflow.domain.aggregates;

import io.mateu.workflow.time.EngineClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** What is due when, on a JVM in Madrid the nights its clocks change; the clock is moved by hand, in real time (Z). */
// Changes JVM-wide state (the engine clock, system properties or logging), so it runs with no other test class.
@Isolated
class StepExecutionClockChangeTest {

    private static final long HOUR = 3_600_000;

    @AfterEach
    void restore() {
        EngineClock.reset();
    }

    private static void at(String instant) {
        EngineClock.set(Clock.fixed(Instant.parse(instant), ZoneId.of("Europe/Madrid")));
    }

    private static StepExecution started(StepType type, long duration, long timeout) {
        var step = new Step("s1", "wd-1", type, "Step", null, null, null, null, false, "t", null, null, null, null,
                duration, null, null, null, null, timeout, 0, false, null, 0, null);
        return StepExecution.create(step, "p-1", 0).start(Process.builder().id("p-1").variables(List.of()).build());
    }

    private static void reachedOnlyAt(StepExecution execution, String justBefore, String due) {
        at(justBefore);
        assertThat(execution.deadlineReached()).as(justBefore).isFalse();
        at(due);
        assertThat(execution.deadlineReached()).as(due).isTrue();
    }

    @Test
    void anHourIsAnHourWhenTheClocksGoForward() {
        at("2027-03-28T00:30:00Z");
        var timer = started(StepType.TIMER, HOUR, 0);
        var timeout = started(StepType.ACTION, 0, HOUR);
        assertThat(timer.getDeadlineAt()).isEqualTo(LocalDateTime.of(2027, 3, 28, 3, 30));
        assertThat(timeout.getDeadlineAt()).isEqualTo(timer.getDeadlineAt());
        reachedOnlyAt(timer, "2027-03-28T01:29:59Z", "2027-03-28T01:30:00Z");
        reachedOnlyAt(timeout, "2027-03-28T01:29:59Z", "2027-03-28T01:30:00Z");
    }

    @Test
    void anHourIsAnHourWhenTheClocksGoBack() {
        at("2027-10-31T00:30:00Z");
        var timer = started(StepType.TIMER, HOUR, 0);
        reachedOnlyAt(timer, "2027-10-31T01:29:59Z", "2027-10-31T01:30:00Z");
        at("2027-10-31T00:30:00Z");
        reachedOnlyAt(started(StepType.TIMER, 2 * HOUR, 0), "2027-10-31T02:29:59Z", "2027-10-31T02:30:00Z");
    }

    /** Started in the repeated hour: read long after, the deadline stored at the start says which of the two it was. */
    @Test
    void aStartInEitherRoundOfTheRepeatedHourKeepsItsOwnDeadline() {
        at("2027-10-31T00:30:00Z");
        var first = started(StepType.ACTION, 0, 3 * HOUR);
        at("2027-10-31T01:30:00Z");
        var second = started(StepType.ACTION, 0, 3 * HOUR);
        assertThat(first.getStartedAt()).isEqualTo(second.getStartedAt());
        at("2027-10-31T02:00:00Z");
        assertThat(first.currentDeadline()).isEqualTo(LocalDateTime.of(2027, 10, 31, 4, 30)).isEqualTo(first.getDeadlineAt());
        assertThat(second.currentDeadline()).isEqualTo(LocalDateTime.of(2027, 10, 31, 5, 30)).isEqualTo(second.getDeadlineAt());
    }

    @Test
    void aDurationBeyondWhatADatabaseStoresFailsTheTimerAndIsNoTimeout() {
        at("2026-12-01T00:00:00Z");
        var timer = started(StepType.TIMER, 400_000_000_000_000L, 0);
        assertThat(timer.getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(timer.getDeadlineAt()).isNull();
        assertThat(started(StepType.ACTION, 0, Long.MAX_VALUE).getDeadlineAt()).isNull();
    }
}
