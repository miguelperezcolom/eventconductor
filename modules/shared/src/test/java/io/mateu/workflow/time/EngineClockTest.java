package io.mateu.workflow.time;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

class EngineClockTest {

    @AfterEach
    void restore() {
        EngineClock.reset();
    }

    @Test
    void defaultsToTheSystemClockInTheDefaultZone() {
        assertThat(EngineClock.get()).isSameAs(EngineClock.system());
        assertThat(EngineClock.zone()).isEqualTo(ZoneId.systemDefault());
        var before = LocalDateTime.now();
        var now = EngineClock.now();
        assertThat(now).isAfterOrEqualTo(before).isBeforeOrEqualTo(LocalDateTime.now());
    }

    @Test
    void readsEverythingFromTheInstalledClock() {
        var fixed = Instant.parse("2030-01-02T03:04:05Z");
        EngineClock.set(Clock.fixed(fixed, ZoneId.of("UTC")));

        assertThat(EngineClock.instant()).isEqualTo(fixed);
        assertThat(EngineClock.millis()).isEqualTo(fixed.toEpochMilli());
        assertThat(EngineClock.now()).isEqualTo(LocalDateTime.of(2030, 1, 2, 3, 4, 5));
        assertThat(EngineClock.today()).isEqualTo(LocalDate.of(2030, 1, 2));
        assertThat(EngineClock.zone()).isEqualTo(ZoneId.of("UTC"));
    }

    @Test
    void nullAndResetRestoreTheSystemClock() {
        EngineClock.set(Clock.fixed(Instant.EPOCH, ZoneId.of("UTC")));
        EngineClock.set(null);
        assertThat(EngineClock.get()).isSameAs(EngineClock.system());

        EngineClock.set(Clock.fixed(Instant.EPOCH, ZoneId.of("UTC")));
        EngineClock.reset();
        assertThat(EngineClock.get()).isSameAs(EngineClock.system());
    }

    private static final ZoneId MADRID = ZoneId.of("Europe/Madrid");

    private static void inMadridAt(String instant) {
        EngineClock.set(Clock.fixed(Instant.parse(instant), MADRID));
    }

    @Test
    void aDurationIsElapsedTimeTheNightClocksGoForward() {
        inMadridAt("2027-03-28T00:30:00Z");
        var start = EngineClock.now();
        assertThat(EngineClock.plus(start, Duration.ofHours(1))).isEqualTo(LocalDateTime.of(2027, 3, 28, 3, 30));
        assertThat(EngineClock.elapsed(start, Duration.ofHours(1), LocalDateTime.of(2027, 3, 28, 3, 20))).isFalse();
        assertThat(EngineClock.between(start, LocalDateTime.of(2027, 3, 28, 3, 30))).isEqualTo(Duration.ofHours(1));
    }

    @Test
    void aDurationIsElapsedTimeTheNightClocksGoBack() {
        // 02:30 the first time round, and an hour later 02:30 again.
        inMadridAt("2027-10-31T00:30:00Z");
        var due = EngineClock.zoned(EngineClock.now()).plusHours(1);
        assertThat(due.toInstant()).isEqualTo(Instant.parse("2027-10-31T01:30:00Z"));
        assertThat(EngineClock.reached(due)).isFalse();
        inMadridAt("2027-10-31T00:50:00Z");   // reads 02:50, past 02:30
        assertThat(EngineClock.reached(due)).isFalse();
        inMadridAt("2027-10-31T01:20:00Z");
        assertThat(EngineClock.reached(due)).isFalse();
        inMadridAt("2027-10-31T01:30:00Z");
        assertThat(EngineClock.reached(due)).isTrue();
    }

    @Test
    void whatIsOnlyComparedWithNowIsPutOffToTheEndOfTheRepeatedHourAndNeverEarly() {
        inMadridAt("2027-10-31T00:50:00Z");
        assertThat(EngineClock.after(Duration.ofMinutes(5))).isEqualTo(LocalDateTime.of(2027, 10, 31, 2, 55));
        assertThat(EngineClock.after(Duration.ofMinutes(20))).isEqualTo(LocalDateTime.of(2027, 10, 31, 3, 0));
        inMadridAt("2027-10-31T01:10:00Z");
        assertThat(EngineClock.inSecondRound()).isTrue();
        assertThat(EngineClock.after(Duration.ofMinutes(20))).isEqualTo(LocalDateTime.of(2027, 10, 31, 2, 30));
    }

    @Test
    void inAZoneWithAFixedOffsetItIsPlainAddition() {
        EngineClock.set(Clock.fixed(Instant.parse("2027-10-31T00:30:00Z"), ZoneId.of("UTC")));
        var now = EngineClock.now();
        assertThat(EngineClock.plus(now, Duration.ofHours(1))).isEqualTo(now.plusHours(1));
        assertThat(EngineClock.after(Duration.ofHours(1))).isEqualTo(now.plusHours(1));
        assertThat(EngineClock.between(now, now.plusHours(1))).isEqualTo(Duration.ofHours(1));
        assertThat(EngineClock.inSecondRound()).isFalse();
    }
}
