package io.mateu.workflow.infra.in.async.processupstreamevent.upstreameventhandlers;

import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.ddd.DomainEventHandler;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class TaskStatusChangedEventHandler implements DomainEventHandler<TaskStatusChanged> {

    final UpdateStepExecutionUseCase updateStepExecutionUseCase;
    final io.mateu.workflow.infra.in.async.processupstreamevent.UnkeyedEventRouter unkeyedEventRouter;

    @Override
    public Class<? extends DomainEvent> eventClass() {
        return TaskStatusChanged.class;
    }

    @Override
    public void handle(TaskStatusChanged e) {
        // A worker that did not echo the process leaves the event unkeyed, so it can land on a
        // pod that does not own the process — the one remaining way two pods reach the same one
        // now that kafka mode has no lock. Send it back out keyed instead of handling it here.
        if (unkeyedEventRouter.rerouted(e)) {
            return;
        }
        updateStepExecutionUseCase.handleReply(new UpdateStepExecutionCommand(e.taskExecutionId(),
                (e.variables() == null ? java.util.List.<io.mateu.workflow.dtos.Variable>of() : e.variables()).stream()
                        .map(variable -> new Variable(variable.name(), variable.value())).toList(),
                runningOn(e), StepExecutionStatus.valueOf(e.status().name()), e.nonRetryable(), e.attempt(), e.invocationId(),
                e.reviewResolved(), e.stateSequence(), e.workerId(), e.actor()), e.processId());
    }

    /** The log line of a RUNNING report that names its worker; nothing for any other (the use case says it). */
    static String runningOn(TaskStatusChanged e) {
        return e.status() == io.mateu.workflow.dtos.events.integration.TaskStatus.RUNNING
                && e.workerId() != null && !e.workerId().isBlank()
                ? "Running on worker " + e.workerId() : "";
    }
}
