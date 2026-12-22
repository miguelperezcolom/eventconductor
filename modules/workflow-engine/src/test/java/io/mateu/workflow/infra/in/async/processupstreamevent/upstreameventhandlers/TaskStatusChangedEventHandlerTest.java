package io.mateu.workflow.infra.in.async.processupstreamevent.upstreameventhandlers;

import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class TaskStatusChangedEventHandlerTest {

    @Mock UpdateStepExecutionUseCase updateStepExecutionUseCase;

    @Mock io.mateu.workflow.infra.in.async.processupstreamevent.UnkeyedEventRouter unkeyedEventRouter;


    @InjectMocks TaskStatusChangedEventHandler handler;

    @Test
    void delegatesToUpdateStepExecutionUseCase() {
        var event = new TaskStatusChanged("se-1", TaskStatus.COMPLETED, List.of(new Variable("k", "v")));
        handler.handle(event);
        verify(updateStepExecutionUseCase).handleReply(any(), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void aRunningReportNamingItsWorkerCarriesTheHolderAndALogLine() {
        handler.handle(TaskStatusChanged.running("se-1", "p-1", 2, "py-1"));

        var command = org.mockito.ArgumentCaptor.forClass(
                io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand.class);
        verify(updateStepExecutionUseCase).handleReply(command.capture(), org.mockito.ArgumentMatchers.eq("p-1"));
        org.assertj.core.api.Assertions.assertThat(command.getValue().workerId()).isEqualTo("py-1");
        org.assertj.core.api.Assertions.assertThat(command.getValue().attempt()).isEqualTo(2);
        org.assertj.core.api.Assertions.assertThat(command.getValue().log()).isEqualTo("Running on worker py-1");
        org.assertj.core.api.Assertions.assertThat(command.getValue().status())
                .isEqualTo(io.mateu.workflow.domain.aggregates.StepExecutionStatus.RUNNING);
    }

    @Test
    void aReportWithoutAWorkerSaysNothingMoreThanBefore() {
        handler.handle(new TaskStatusChanged("se-1", TaskStatus.RUNNING, List.of(), "p-1", false, 1));

        var command = org.mockito.ArgumentCaptor.forClass(
                io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand.class);
        verify(updateStepExecutionUseCase).handleReply(command.capture(), org.mockito.ArgumentMatchers.eq("p-1"));
        org.assertj.core.api.Assertions.assertThat(command.getValue().workerId()).isNull();
        org.assertj.core.api.Assertions.assertThat(command.getValue().log()).isEmpty();
    }
}
