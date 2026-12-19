package io.mateu.workflow.application.usecases.canceltask;

import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.application.out.FormsMetrics;
import io.mateu.workflow.domain.FormExecutionStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@Slf4j
@RequiredArgsConstructor
public class CancelTaskUseCase {

    final FormExecutionRepository formExecutionRepository;
    final FormsMetrics formsMetrics;
    final io.mateu.workflow.application.services.HumanTaskEvents humanTaskEvents;

    /**
     * Cancels the open tasks of a step execution the engine no longer waits for (the process was
     * cancelled, the step timed out or escalated elsewhere). A task already completed or cancelled
     * keeps its status: what someone submitted is not rewritten as never having happened.
     */
    public void handle(CancelTaskCommand command) {
        formExecutionRepository.findByStepExecutionId(command.taskId()).stream()
                .filter(io.mateu.workflow.domain.FormExecution::isOpen)
                // Open when it is written, not only when it was found: a completion that got there first stays.
                .forEach(execution -> formExecutionRepository.update(execution.id(), current -> current.isOpen()
                        ? current.withStatus(FormExecutionStatus.CANCELLED) : null).ifPresent(cancelled -> {
                    formsMetrics.taskCancelled(cancelled.formId(), FormsMetrics.durationOf(cancelled));
                    humanTaskEvents.changed(cancelled, io.mateu.workflow.dtos.events.integration.HumanTaskChanged.CANCELLED);
                }));
    }

}
