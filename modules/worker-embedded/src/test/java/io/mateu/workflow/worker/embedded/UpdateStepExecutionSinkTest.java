package io.mateu.workflow.worker.embedded;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class UpdateStepExecutionSinkTest {

    private final UpdateStepExecutionUseCase useCase = mock(UpdateStepExecutionUseCase.class);
    private final UpdateStepExecutionSink sink = new UpdateStepExecutionSink(useCase);
    private final TaskExecutionRequested task =
            new TaskExecutionRequested("tx-1", "p-1", "wf", "step", "place-order@1", List.of());

    private UpdateStepExecutionCommand capture() {
        var captor = ArgumentCaptor.forClass(UpdateStepExecutionCommand.class);
        verify(useCase).handle(captor.capture());
        return captor.getValue();
    }

    @Test
    void running_updates_the_step_to_running_keyed_by_task_execution_id() {
        sink.running(task);

        var command = capture();
        assertThat(command.stepId()).isEqualTo("tx-1");
        assertThat(command.status()).isEqualTo(StepExecutionStatus.RUNNING);
    }

    @Test
    void completed_updates_to_completed_with_domain_variables() {
        sink.completed(task, List.of(new io.mateu.workflow.dtos.Variable("total", "30")));

        var command = capture();
        assertThat(command.status()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(command.variables()).containsExactly(new Variable("total", "30"));
    }

    @Test
    void failed_updates_to_error_and_carries_the_reason_in_the_log() {
        sink.failed(task, List.of(), "OUT_OF_STOCK");

        var command = capture();
        assertThat(command.status()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(command.log()).isEqualTo("OUT_OF_STOCK");
    }

    @Test
    void every_reply_to_an_agent_task_echoes_its_attempt_and_invocation() {
        var agent = new TaskExecutionRequested("tx-2", "p-1", "wf", "assess", "run-agent@1", List.of(), 3, null, "inv-1");
        var other = mock(UpdateStepExecutionUseCase.class);
        var agentSink = new UpdateStepExecutionSink(other);
        agentSink.running(agent);
        agentSink.completed(agent, List.of());
        agentSink.failed(agent, List.of(), "AGENT_FAILED");
        var captor = ArgumentCaptor.forClass(UpdateStepExecutionCommand.class);
        verify(other, org.mockito.Mockito.times(3)).handle(captor.capture());
        assertThat(captor.getAllValues()).allSatisfy(command -> {
            assertThat(command.attempt()).isEqualTo(3);
            assertThat(command.invocationId()).isEqualTo("inv-1");
        });
    }

    @Test
    void mid_task_reports_reach_the_log_the_resources_and_the_process() {
        var logs = mock(io.mateu.workflow.application.usecases.stepexecution.update.RegisterLogMessageUseCase.class);
        var resources = mock(io.mateu.workflow.application.usecases.stepexecution.update.RegisterTaskResourceUseCase.class);
        var full = new UpdateStepExecutionSink(useCase, logs, resources);

        full.logged(task, io.mateu.workflow.dtos.MessageType.Warning, "slow upstream");
        full.resourceCreated(task, "Invoice", "https://example.com/i.pdf");
        full.variablesUpdated(task, List.of(new io.mateu.workflow.dtos.Variable("progress", "50")));

        verify(logs).handle(new io.mateu.workflow.application.usecases.stepexecution.update.RegisterLogMessageCommand(
                "tx-1", io.mateu.workflow.dtos.MessageType.Warning, "slow upstream"));
        verify(resources).handle(org.mockito.ArgumentMatchers.eq("tx-1"), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("link"), org.mockito.ArgumentMatchers.eq("Invoice"),
                org.mockito.ArgumentMatchers.eq("https://example.com/i.pdf"));
        var command = capture();
        assertThat(command.status()).isEqualTo(StepExecutionStatus.RUNNING);
        assertThat(command.variables()).containsExactly(new Variable("progress", "50"));
    }

    @Test
    void without_the_log_and_resource_use_cases_those_reports_are_dropped() {
        sink.logged(task, io.mateu.workflow.dtos.MessageType.Info, "x");
        sink.resourceCreated(task, "n", "https://example.com");

        org.mockito.Mockito.verifyNoInteractions(useCase);
    }
}
