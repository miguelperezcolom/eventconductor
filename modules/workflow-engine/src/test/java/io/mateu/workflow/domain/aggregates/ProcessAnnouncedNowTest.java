package io.mateu.workflow.domain.aggregates;

import io.mateu.workflow.time.EngineClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.Clock;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** What orders the read model follows the process's changes, not the clocks of the pods that made them. */
@Isolated("changes the engine's clock")
class ProcessAnnouncedNowTest {

    @AfterEach
    void systemClock() {
        EngineClock.reset();
    }

    private static void clockIs(Duration offset) {
        EngineClock.set(Clock.offset(Clock.systemDefaultZone(), offset));
    }

    @Test
    void aPodWhoseClockIsBehindAnnouncesAfterThePreviousOne() {
        var process = Process.builder().id("p").build();
        var running = process.announcedNow();
        clockIs(Duration.ofMinutes(-5));
        var completed = process.announcedNow();
        assertThat(completed).isEqualTo(running.plusNanos(1_000_000));
        assertThat(process.getAnnouncedAt()).isEqualTo(completed);
    }

    @Test
    void aRestartOfAFinishedProcessIsLaterStill() {
        var process = Process.builder().id("p").build().announcedAt(EngineClock.now().plusHours(1));
        var first = process.announcedNow();
        assertThat(process.announcedNow()).isAfter(first);
    }

    @Test
    void withTheClocksTogetherItIsTheTimeItIs() {
        var process = Process.builder().id("p").build().announcedAt(EngineClock.now().minusSeconds(1));
        var before = EngineClock.now();
        assertThat(process.announcedNow()).isAfterOrEqualTo(before);
    }
}
