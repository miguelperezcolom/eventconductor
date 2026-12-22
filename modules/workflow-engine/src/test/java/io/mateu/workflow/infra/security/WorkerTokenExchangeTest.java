package io.mateu.workflow.infra.security;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.security.Initiator;
import io.mateu.workflow.security.signing.SigningKeys;
import io.mateu.workflow.security.signing.TaskAssertion;
import io.mateu.workflow.security.signing.TokenExchanger;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What the engine checks before it gets a token on behalf of a task's initiator. A task's assertion outlives the
 * task (it is valid for as long as a task may take), so holding one is not enough: the task must not have ended.
 */
class WorkerTokenExchangeTest {

    static final SigningKeys ENGINE = SigningKeys.generated();
    static final Initiator ANA = new Initiator("user", "ana", List.of("agent"), List.of(), Map.of());

    static String assertionOf(String taskId, Initiator initiator) {
        var task = new TaskExecutionRequested(taskId, "p-1", "invoice", "charge", "charge",
                List.of(new Variable("amount", "42")), 1).withInitiator(initiator);
        return TaskAssertion.sign(ENGINE, "eventconductor", "payments", task, Duration.ofHours(24));
    }

    static WorkerTokenExchange exchange() {
        // The identity provider is never reached: every case here is decided before the exchange.
        return new WorkerTokenExchange(new TokenExchanger("http://127.0.0.1:1/token", "engine", "secret"), ENGINE,
                "eventconductor", "idp", Duration.ofMinutes(5), List.of("orders-api"));
    }

    static void refused(WorkerTokenExchange exchange, String assertion, int status, String code) {
        assertThatThrownBy(() -> exchange.exchange(assertion, "orders-api", List.of()))
                .isInstanceOfSatisfying(WorkerTokenExchange.Refused.class, refusal -> {
                    org.assertj.core.api.Assertions.assertThat(refusal.status()).isEqualTo(status);
                    org.assertj.core.api.Assertions.assertThat(refusal.code()).isEqualTo(code);
                });
    }

    @Test
    void aTaskThatHasEndedGetsNoTokenHoweverValidItsAssertionStillIs() {
        var exchange = exchange().withFinishedTasks(Set.of("t-done")::contains);

        refused(exchange, assertionOf("t-done", ANA), 409, "TASK_FINISHED");
        // A task still running passes that check and is judged on the rest: here, it runs for no user.
        refused(exchange, assertionOf("t-live", null), 422, "NO_INITIATOR");
    }

    @Test
    void anAudienceTheEngineMayNotObtainAndAnAssertionThatIsNotItsOwnAreRefusedFirst() {
        var exchange = exchange().withFinishedTasks(taskId -> true);

        assertThatThrownBy(() -> exchange.exchange(assertionOf("t-1", ANA), "another-api", List.of()))
                .isInstanceOfSatisfying(WorkerTokenExchange.Refused.class, refusal ->
                        org.assertj.core.api.Assertions.assertThat(refusal.code()).isEqualTo("AUDIENCE_NOT_ALLOWED"));
        var foreign = TaskAssertion.sign(SigningKeys.generated(), "eventconductor", "payments",
                new TaskExecutionRequested("t-1", "p-1", "invoice", "charge", "charge", List.of(), 1).withInitiator(ANA),
                Duration.ofHours(1));
        refused(exchange, foreign, 401, "TASK_ASSERTION_INVALID");
    }
}
