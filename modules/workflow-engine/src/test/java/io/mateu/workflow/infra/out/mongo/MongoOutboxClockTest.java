package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventUseCase;
import io.mateu.workflow.time.EngineClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** The outbox's grace and claims, which are elapsed time, on the two nights the clocks change (Europe/Madrid, 2027). */
class MongoOutboxClockTest {

    static final ZoneId MADRID = ZoneId.of("Europe/Madrid");

    public record Happened(String what) implements DomainEvent {
    }

    MongoOutbox outbox;
    final AtomicBoolean fails = new AtomicBoolean();
    Runnable meanwhile = () -> { };

    @BeforeEach
    void outbox() {
        outbox = new MongoOutbox(MongoTestDatabase.fresh());
        outbox.processDomainEventUseCase = mock(ProcessDomainEventUseCase.class);
        doAnswer(invocation -> {
            meanwhile.run();
            if (fails.get()) {
                throw new DataAccessResourceFailureException("the database went away");
            }
            return null;
        }).when(outbox.processDomainEventUseCase).handle(any());
    }

    @AfterEach
    void clock() {
        EngineClock.reset();
    }

    private static void at(String instant) {
        EngineClock.set(Clock.fixed(Instant.parse(instant), MADRID));
    }

    private void deliveringForTwoSeconds(String from, String to) {
        at(from);
        meanwhile = () -> {
            at(to);
            assertThat(outbox.claimNext(60_000)).as("taken by a relay two seconds into its 60 s of grace").isEmpty();
        };
        outbox.raise(List.of(new Happened("x")), io.mateu.workflow.crypto.SensitiveNames.NONE);
    }

    @Test
    void controlAnOrdinaryNight() {
        deliveringForTwoSeconds("2027-03-27T00:59:59Z", "2027-03-27T01:00:01Z");
    }

    @Test
    void theHourThatIsSkippedDoesNotUseUpTheGrace() {
        deliveringForTwoSeconds("2027-03-28T00:59:59Z", "2027-03-28T01:00:01Z");
    }

    private void abandonedIsTakenTwoMinutesLater(String from, String to) {
        at(from);
        fails.set(true);
        assertThatThrownBy(() -> outbox.raise(List.of(new Happened("x")), io.mateu.workflow.crypto.SensitiveNames.NONE))
                .isInstanceOf(DataAccessResourceFailureException.class);
        at(to);
        assertThat(outbox.claimNext(60_000)).as("claimable two minutes after it failed").isPresent();
    }

    @Test
    void controlAnAbandonedEventOnAnOrdinaryNight() {
        abandonedIsTakenTwoMinutesLater("2027-10-30T00:59:00Z", "2027-10-30T01:01:00Z");
    }

    @Test
    void theHourThatIsRepeatedDoesNotHoldBackAnAbandonedEvent() {
        abandonedIsTakenTwoMinutesLater("2027-10-31T00:59:00Z", "2027-10-31T01:01:00Z");
    }
}
