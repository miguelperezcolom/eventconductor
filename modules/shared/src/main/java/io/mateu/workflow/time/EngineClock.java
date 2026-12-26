package io.mateu.workflow.time;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * The engine's one source of <em>business time</em>: every moment the engine records on a process
 * or a step, or compares against one (a start, a finish, a TIMER's due moment, a timeout deadline,
 * a retry's backoff, a cron occurrence, a retention cut-off), is read here rather than from
 * {@code LocalDateTime.now()}.
 *
 * <p>In production it is {@link Clock#systemDefaultZone()} — the clock the engine always read, in
 * the zone its {@code LocalDateTime} columns have always been in — so nothing changes. The Spring
 * context exposes the same clock as the {@code eventconductorClock} bean and installs it here when
 * it starts; the test kit ({@code workflow-test}) installs a clock it can move, which is how a test
 * waits three days in a millisecond.
 *
 * <p>A static holder, not only a bean, because the reads it replaces are in domain objects
 * ({@code StepExecution.start}, {@code ProcessReply.of}) and static helpers that are not Spring
 * beans and should not become ones to be told the time.
 *
 * <p><b>Not business time, and so deliberately not read here:</b> elapsed-time measurement for
 * metrics ({@code System.nanoTime()}), the outbox's delivery claims and leases, a synchronous HTTP
 * caller's real wait, cache TTLs (rules, OAuth tokens) and placement bookkeeping. Those are about
 * threads and sockets waiting in real time, and skipping them would not simulate anything.
 *
 * <h2>Durations, in a zone that changes its clocks</h2>
 *
 * <p>The engine stores its moments as local date-times in this zone. Added to one of them, {@code PT1H} is an hour
 * of the clock on the wall, which is not an hour the night the clocks change; so everything that adds a duration to
 * a moment, or asks whether one has gone by, does it here, on the instant behind the local time.
 *
 * <p>What a local time cannot say is which of the two it is within the hour that is repeated when the clocks go
 * back. A recorded moment is taken for the latest of the two that has already come ({@link #zoned}), and what is
 * uncertain is settled so that nothing happens early: at worst a wait that touches that hour ends up to an hour
 * late. In a zone with a fixed offset (UTC) none of this arises.
 */
public final class EngineClock {

    private static final Clock SYSTEM = Clock.systemDefaultZone();

    private static volatile Clock clock = SYSTEM;

    private EngineClock() {
    }

    /** The clock currently in force. */
    public static Clock get() {
        return clock;
    }

    /** Installs {@code newClock}; {@code null} restores the system clock. */
    public static void set(Clock newClock) {
        clock = newClock == null ? SYSTEM : newClock;
    }

    /** Restores the system clock. */
    public static void reset() {
        clock = SYSTEM;
    }

    /** The system clock in the default zone — what the engine read before this class existed. */
    public static Clock system() {
        return SYSTEM;
    }

    /** {@code LocalDateTime.now()}, from the engine clock. */
    public static LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    /** {@code Instant.now()}, from the engine clock. */
    public static Instant instant() {
        return clock.instant();
    }

    /** {@code System.currentTimeMillis()}, from the engine clock. */
    public static long millis() {
        return clock.millis();
    }

    /** {@code LocalDate.now()}, from the engine clock. */
    public static LocalDate today() {
        return LocalDate.now(clock);
    }

    /** The zone the engine's {@code LocalDateTime}s are in. */
    public static ZoneId zone() {
        return clock.getZone();
    }

    /** How far the clock of the node that recorded a moment may be ahead of this one's. */
    private static final Duration CLOCK_SKEW = Duration.ofMinutes(1);

    /**
     * A moment the engine recorded, as the instant it was. Within the repeated hour of the night the clocks go
     * back it is the second time round once that has come, and the first until then: exact when read as soon as
     * it is recorded.
     */
    public static ZonedDateTime zoned(LocalDateTime recorded) {
        var moment = recorded.atZone(zone());
        var secondTimeRound = moment.withLaterOffsetAtOverlap();
        return secondTimeRound.toInstant().isAfter(instant().plus(CLOCK_SKEW)) ? moment : secondTimeRound;
    }

    /** {@code recorded} and {@code elapsed} of real time, on the engine's clock. */
    public static LocalDateTime plus(LocalDateTime recorded, Duration elapsed) {
        return zoned(recorded).plus(elapsed).toLocalDateTime();
    }

    /** The real time between two recorded moments. */
    public static Duration between(LocalDateTime start, LocalDateTime end) {
        return Duration.between(zoned(start), zoned(end));
    }

    /** Whether {@code period} of real time has gone by from {@code start} to {@code now}, both recorded moments. */
    public static boolean elapsed(LocalDateTime start, Duration period, LocalDateTime now) {
        return !zoned(now).isBefore(zoned(start).plus(period));
    }

    /**
     * The moment to store for something due {@code delay} from now that is found by comparing it with
     * {@link #now()} and by nothing else (a retry's wake, a lock's lease): never early. Due within the second
     * round of the repeated hour, it would read as past during the first, so it is put off to the end of that hour.
     */
    public static LocalDateTime after(Duration delay) {
        return stored(ZonedDateTime.now(clock).plus(delay));
    }

    /** {@code due} as {@link #after} stores it. */
    public static LocalDateTime stored(ZonedDateTime due) {
        if (inSecondRound(due) && !inSecondRound(ZonedDateTime.now(clock))) {
            return zone().getRules().getTransition(due.toLocalDateTime()).getDateTimeBefore();
        }
        return due.toLocalDateTime();
    }

    /**
     * Whether a moment has come, given both ways: as stored, and as the instant it was computed to be. During the
     * first round of the repeated hour a moment of the second one already reads as past, and the instant decides.
     */
    public static boolean reached(ZonedDateTime due) {
        var now = ZonedDateTime.now(clock);
        if (now.toLocalDateTime().isBefore(due.toLocalDateTime())) {
            return false;
        }
        return !inFirstRound(now) || !now.toInstant().isBefore(due.toInstant());
    }

    /** Whether it is now the second time round of an hour repeated because the clocks went back. */
    public static boolean inSecondRound() {
        return inSecondRound(ZonedDateTime.now(clock));
    }

    private static boolean inSecondRound(ZonedDateTime moment) {
        return !moment.withEarlierOffsetAtOverlap().getOffset().equals(moment.getOffset());
    }

    private static boolean inFirstRound(ZonedDateTime moment) {
        return !moment.withLaterOffsetAtOverlap().getOffset().equals(moment.getOffset());
    }
}
