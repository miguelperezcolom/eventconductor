package io.mateu.workflow.application.usecases.escalatetask;

import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.application.services.HumanTaskEvents;
import io.mateu.workflow.application.services.TaskInboxOrder;
import io.mateu.workflow.application.usecases.createtask.CreateTaskUseCase;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.FormExecutionStatus;
import io.mateu.workflow.dtos.events.integration.HumanTaskChanged;
import io.mateu.workflow.dtos.humantasks.HumanTaskEscalationRequested;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Applies an escalation the engine fired to the task it is about: records its level and when, and for
 * a {@code reassign} gives the task to whoever it names now. Once: a task already at this level (a
 * redelivery) is left alone. A task that is no longer open is only marked — an escalation never
 * reopens a task, and for an {@code escalateTo} the engine's cancellation closes it.
 *
 * <p>Announced as an {@code escalated} task event (and {@code assigned} when it now has an assignee):
 * the hook a notification hangs on.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EscalateTaskUseCase {

    final FormExecutionRepository formExecutionRepository;
    final HumanTaskEvents humanTaskEvents;

    public void handle(HumanTaskEscalationRequested escalation) {
        var to = escalation.reassignTo();
        for (var found : formExecutionRepository.findByStepExecutionId(escalation.taskExecutionId())) {
            // Decided on the task as it is stored when the escalation is written, not as it was found: one
            // completed in between stays completed, with its answers.
            var written = formExecutionRepository.update(found.id(), task -> {
                if (task.escalations() >= escalation.level()) {
                    return null;
                }
                var escalated = task.withEscalationLevel(escalation.level()).withEscalatedAt(TaskInboxOrder.nowUtc());
                return to != null && task.isOpen() ? reassigned(escalated, to) : escalated;
            });
            if (written.isEmpty()) {
                log.debug("Task {} is already at escalation {} or gone; ignoring escalation {}", found.id(),
                        found.escalations(), escalation.level());
                continue;
            }
            var escalated = written.get();
            humanTaskEvents.changed(escalated, HumanTaskChanged.ESCALATED);
            if (to != null && escalated.isOpen() && escalated.isAssigned()) {
                humanTaskEvents.changed(escalated, HumanTaskChanged.ASSIGNED);
            }
        }
    }

    private static FormExecution reassigned(FormExecution task, io.mateu.workflow.dtos.humantasks.HumanTaskAssignment to) {
        return task.withUserId(to.assignee())
                .withStatus(to.assignee() == null ? FormExecutionStatus.PENDING : FormExecutionStatus.ASSIGNED)
                .withCandidateUsers(to.candidateUsers())
                .withCandidateGroups(CreateTaskUseCase.groups(to.candidateGroups()))
                .withRestricted(to.restricted() || task.isRestricted());
    }
}
