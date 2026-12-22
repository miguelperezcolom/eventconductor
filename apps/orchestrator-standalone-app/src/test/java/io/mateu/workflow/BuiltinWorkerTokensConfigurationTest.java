package io.mateu.workflow;

import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.infra.security.WorkerTokenExchange;
import io.mateu.workflow.security.Initiator;
import io.mateu.workflow.security.signing.SigningKeys;
import io.mateu.workflow.security.signing.TokenExchanger;
import io.mateu.workflow.worker.api.TaskTokens;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The built-in workers in the orchestrator get their on-behalf-of tokens from the engine beside them, unless the
 * workers' own exchange is configured. Found by the pre-2.53 chaos campaign: every on-behalf-of HTTP_CALL failed
 * in kafka mode with "No token exchange is configured for this worker".
 */
class BuiltinWorkerTokensConfigurationTest {

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(BuiltinWorkerTokensConfiguration.class);

    static TaskExecutionRequested task() {
        return new TaskExecutionRequested("t-1", "p-1", "wf", "lookup", "http-call@1", List.of())
                .withInitiator(new Initiator("user", "alice", List.of(), List.of(), java.util.Map.of()));
    }

    static WorkerTokenExchange exchange() {
        return new WorkerTokenExchange(new TokenExchanger("http://127.0.0.1:1/token", "c", "s"),
                SigningKeys.generated(), "engine", "https://idp", Duration.ofMinutes(5), Set.of("orders-api"));
    }

    @Test
    void theEnginesExchangeIsUsedWhenTheWorkersOwnIsNotConfigured() {
        // An engine exchange that is reached: an audience it does not allow is refused by the engine itself, which
        // shows the call went there (and not to TaskTokens.NONE).
        runner.withBean(WorkerTokenExchange.class, BuiltinWorkerTokensConfigurationTest::exchange).run(context -> {
            var tokens = context.getBean(TaskTokens.class);
            assertThatThrownBy(() -> tokens.tokenFor(task(), "payroll-api", List.of()))
                    .isInstanceOf(TokenExchanger.TokenExchangeException.class)
                    .hasMessageContaining("may not obtain tokens for 'payroll-api'");
        });
    }

    @Test
    void withNoExchangeAnywhereACallSaysWhatToSet() {
        runner.run(context -> assertThatThrownBy(() -> context.getBean(TaskTokens.class)
                .tokenFor(task(), "orders-api", List.of()))
                .hasMessageContaining("workflow.security.token-exchange"));
    }

    @Test
    void aProcessThatRunsForNobodyGetsNoToken() {
        runner.withBean(WorkerTokenExchange.class, BuiltinWorkerTokensConfigurationTest::exchange).run(context ->
                assertThatThrownBy(() -> context.getBean(TaskTokens.class).tokenFor(
                        new TaskExecutionRequested("t-2", "p-2", "wf", "lookup", "http-call@1", List.of()), "orders-api", List.of()))
                        .isInstanceOf(TaskTokens.NoInitiatorException.class));
    }

    @Test
    void theWorkersOwnExchangeWins() {
        runner.withPropertyValues("eventconductor.worker.token-exchange.mode=direct")
                .run(context -> assertThat(context).doesNotHaveBean(TaskTokens.class));
    }
}
