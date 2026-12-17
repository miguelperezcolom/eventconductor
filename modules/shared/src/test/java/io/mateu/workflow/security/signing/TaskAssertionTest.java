package io.mateu.workflow.security.signing;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.security.Initiator;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A worker's check that a task is one the engine sent it: signed, for it, unexpired, unchanged, not done before. */
class TaskAssertionTest {

    static final SigningKeys ENGINE = SigningKeys.generated();
    static final Initiator ANA = new Initiator("user", "ana", List.of("agent"), List.of(), Map.of());
    static final TaskExecutionRequested TASK = new TaskExecutionRequested("t-1", "p-1", "invoice", "charge", "charge",
            List.of(new Variable("amount", "42"), new Variable("currency", "EUR")), 1).withInitiator(ANA);

    static TaskAssertionVerifier verifier(TaskAssertionVerifier.Mode mode, List<String> audiences, Clock clock) {
        return new TaskAssertionVerifier(mode, ENGINE::publicJwks, "eventconductor", audiences, Duration.ofSeconds(5), clock);
    }

    static TaskExecutionRequested signed(TaskExecutionRequested task, String topic, Duration ttl) {
        return task.withAssertion(TaskAssertion.sign(ENGINE, "eventconductor", topic, task, ttl));
    }

    @Test
    void aTaskTheEngineSignedVerifiesWhateverOrderItsVariablesArriveIn() {
        var task = signed(TASK, "payments", Duration.ofHours(1));
        // gRPC and HTTP hand the variables over as a map: another order, same task.
        var reordered = new TaskExecutionRequested("t-1", "p-1", "invoice", "charge", "charge",
                List.of(new Variable("currency", "EUR"), new Variable("amount", "42")), 1)
                .withInitiator(ANA).withAssertion(task.assertion());

        assertThat(verifier(TaskAssertionVerifier.Mode.ENFORCE, List.of("payments"), null).verify(reordered).valid()).isTrue();
    }

    @Test
    void unsignedForgedTamperedMisaddressedOrExpiredTasksAreRefusedWithTheReason() {
        var v = verifier(TaskAssertionVerifier.Mode.ENFORCE, List.of("payments"), null);
        var task = signed(TASK, "payments", Duration.ofHours(1));

        assertThat(v.verify(TASK).reason()).isEqualTo("unsigned");
        assertThat(v.verify(TASK.withAssertion("x.y.z")).reason()).isEqualTo("not a JWS");
        assertThat(v.verify(TASK.withAssertion(TaskAssertion.sign(SigningKeys.generated(), "eventconductor", "payments",
                TASK, Duration.ofHours(1)))).reason()).isEqualTo("bad signature");
        var richer = new TaskExecutionRequested("t-1", "p-1", "invoice", "charge", "charge",
                List.of(new Variable("amount", "42000"), new Variable("currency", "EUR")), 1)
                .withInitiator(ANA).withAssertion(task.assertion());
        assertThat(v.verify(richer).reason()).startsWith("digest mismatch");
        var someoneElse = TASK.withInitiator(new Initiator("user", "mallory", List.of("admin"), List.of(), Map.of()))
                .withAssertion(task.assertion());
        assertThat(v.verify(someoneElse).reason()).startsWith("digest mismatch");
        var otherTask = new TaskExecutionRequested("t-2", "p-1", "invoice", "charge", "charge", TASK.variables(), 1)
                .withInitiator(ANA).withAssertion(task.assertion());
        assertThat(v.verify(otherTask).reason()).startsWith("for another task");
        assertThat(v.verify(signed(TASK, "mail", Duration.ofHours(1))).reason()).startsWith("not for this worker");
        var later = Clock.fixed(Instant.now().plus(Duration.ofHours(2)), ZoneOffset.UTC);
        assertThat(verifier(TaskAssertionVerifier.Mode.ENFORCE, List.of(), later).verify(task).reason()).startsWith("expired");
    }

    @Test
    void aTaskAlreadyDoneHereIsAReplayAndARedeliveryBeforeThatIsNot() {
        var v = verifier(TaskAssertionVerifier.Mode.ENFORCE, List.of(), null);
        var task = signed(TASK, "payments", Duration.ofHours(1));

        var first = v.verify(task);
        assertThat(first.valid()).isTrue();
        assertThat(v.verify(task).valid()).as("redelivered while running").isTrue();
        v.done(first.jti());
        assertThat(v.verify(task).outcome()).isEqualTo(TaskAssertionVerifier.Outcome.ALREADY_DONE);
    }
}
