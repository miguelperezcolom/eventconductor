package io.mateu.workflow.worker.embedded;

import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.infra.security.WorkerTokenExchange;
import io.mateu.workflow.security.Initiator;
import io.mateu.workflow.security.signing.TokenExchanger;
import io.mateu.workflow.worker.api.TaskTokens;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** An embedded worker's tokenFor goes through the engine's token exchange in the same JVM. */
class EngineMediatedTokensTest {

    static TaskExecutionRequested task(Initiator initiator) {
        return new TaskExecutionRequested("tx-1", "p-1", "wf", "step", "call@1", List.of()).withInitiator(initiator)
                .withAssertion("jws");
    }

    @Test
    void theEnginesExchangeAnswersAndItsRefusalsMapToTheWorkerApi() {
        var exchange = mock(WorkerTokenExchange.class);
        var ana = new Initiator(Initiator.USER, "ana", null, null, null);
        when(exchange.exchange(eq("jws"), eq("orders-api"), any())).thenReturn(new WorkerTokenExchange.Token("at-1", 60));
        when(exchange.exchange(eq("jws"), eq("gone"), any()))
                .thenThrow(new WorkerTokenExchange.Refused(422, "NO_INITIATOR", "nobody"));
        when(exchange.exchange(eq("jws"), eq("billing"), any()))
                .thenThrow(new WorkerTokenExchange.Refused(403, "AUDIENCE_NOT_ALLOWED", "no"));
        var tokens = WorkerEmbeddedAutoConfiguration.engineMediated(exchange);

        assertThat(tokens.tokenFor(task(ana), "orders-api", List.of())).isEqualTo("at-1");
        assertThatThrownBy(() -> tokens.tokenFor(task(ana), "gone", List.of()))
                .isInstanceOf(TaskTokens.NoInitiatorException.class);
        assertThatThrownBy(() -> tokens.tokenFor(task(ana), "billing", List.of()))
                .isInstanceOfSatisfying(TokenExchanger.TokenExchangeException.class, e -> assertThat(e.status()).isEqualTo(403));
        assertThatThrownBy(() -> tokens.tokenFor(task(Initiator.SYSTEM), "orders-api", List.of()))
                .isInstanceOf(TaskTokens.NoInitiatorException.class);
    }
}
