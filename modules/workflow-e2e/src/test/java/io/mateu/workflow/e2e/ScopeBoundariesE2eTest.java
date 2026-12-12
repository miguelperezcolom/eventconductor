package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * End-to-end: scopes and their boundaries on the real engine — real timers, the message surface, a worker's
 * failure code — with the child processes cancelled or rolled back by the engine's own cascade.
 */
class ScopeBoundariesE2eTest extends AbstractE2eTest {

    private void sendMessage(String messageName, String correlationKey) {
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(
                new MessageReceived(messageName, correlationKey, List.of())));
    }

    private List<io.mateu.workflow.domain.aggregates.Process> childrenOf(String businessKey, String stepId) {
        var ids = steps(businessKey).stream().filter(s -> stepId.equals(s.getStepId())).map(StepExecution::getId).toList();
        return processRepository.findAll().stream()
                .filter(p -> p.getParentStepExecutionId() != null && ids.contains(p.getParentStepExecutionId()))
                .toList();
    }

    @Test
    void theDeadlineInterruptsAndRollsBackTheScopeAfterTheRemindersFired() {
        worker.on("bloquear", TestWorker.succeed());
        worker.on("liberar", TestWorker.succeed());
        worker.on("confirmar", TestWorker.deferForever());
        worker.on("recordar", TestWorker.succeed());
        worker.on("avisar", TestWorker.succeed());

        createProcess("scope-deadline", "sc-e2e-1");

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(process("sc-e2e-1").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        var scope = step("sc-e2e-1", "reservar");
        assertThat(scope.getStatus()).isEqualTo(StepExecutionStatus.CANCELLED);
        assertThat(scope.getBoundaryOutcome()).isEqualTo("interrupted:plazo");
        assertThat(worker.invocationsOf("avisar")).isEqualTo(1);
        assertThat(worker.invocationsOf("recordar")).isGreaterThanOrEqualTo(2);
        assertThat(worker.invocationsOf("confirmada")).isZero();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(childrenOf("sc-e2e-1", "reservar")).extracting(p -> p.getStatus())
                    .containsExactly(ProcessStatus.COMPENSATED);
            assertThat(worker.invocationsOf("liberar")).isEqualTo(1);
        });
        // The reminders stop with the scope.
        int reminders = worker.invocationsOf("recordar");
        await().during(Duration.ofMillis(900)).atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(worker.invocationsOf("recordar")).isEqualTo(reminders));
    }

    @Test
    void aMessageCallsTheScopeOffAndRollsItBack() {
        worker.on("bloquear", TestWorker.succeed());
        worker.on("liberar", TestWorker.succeed());
        worker.on("confirmar", TestWorker.deferForever());
        worker.on("anular", TestWorker.succeed());

        createProcess("scope-cancel-error", "sc-e2e-2");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(worker.invocationsOf("confirmar")).isEqualTo(1));

        sendMessage("anular-reserva", "sc-e2e-2");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(process("sc-e2e-2").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
            assertThat(worker.invocationsOf("liberar")).isEqualTo(1);
        });
        assertThat(step("sc-e2e-2", "reservar").getBoundaryOutcome()).isEqualTo("interrupted:anulada");
        assertThat(worker.invocationsOf("anular")).isEqualTo(1);
        assertThat(worker.invocationsOf("alternativas")).isZero();
        assertThat(worker.invocationsOf("confirmada")).isZero();
    }

    @Test
    void aWorkersBusinessErrorIsCaughtAndTheProcessGoesOn() {
        worker.on("bloquear", TestWorker.succeed());
        worker.on("liberar", TestWorker.succeed());
        worker.on("confirmar", TestWorker.failWith("[non-retryable] SIN_DISPONIBILIDAD: the hotel is full"));
        worker.on("alternativas", TestWorker.succeed());

        createProcess("scope-cancel-error", "sc-e2e-3");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("sc-e2e-3").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        var scope = step("sc-e2e-3", "reservar");
        assertThat(scope.getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(scope.getFailureCode()).isEqualTo("SIN_DISPONIBILIDAD");
        assertThat(scope.getBoundaryOutcome()).isEqualTo("caught:sin-hab");
        assertThat(worker.invocationsOf("alternativas")).isEqualTo(1);
        assertThat(worker.invocationsOf("confirmada")).isZero();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(childrenOf("sc-e2e-3", "reservar")).extracting(p -> p.getStatus())
                        .containsExactly(ProcessStatus.COMPENSATED));
    }

    @Test
    void anotherErrorFailsTheProcess() {
        worker.on("bloquear", TestWorker.succeed());
        worker.on("liberar", TestWorker.succeed());
        worker.on("confirmar", TestWorker.failWith("[non-retryable] PROVEEDOR_CAIDO"));

        createProcess("scope-cancel-error", "sc-e2e-4");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("sc-e2e-4").getStatus()).isEqualTo(ProcessStatus.ERROR));
        assertThat(step("sc-e2e-4", "reservar").getFailureCode()).isEqualTo("PROVEEDOR_CAIDO");
        assertThat(worker.invocationsOf("alternativas")).isZero();
    }
}
