package io.mateu.workflow.application.usecases.correlatemessage.completemessagestep;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.services.MessageSubscriptionService;
import io.mateu.workflow.domain.services.MessageCorrelation;
import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.MessageType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.UUID;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

@Service
@RequiredArgsConstructor
@Slf4j
public class CompleteMessageStepHandler {

    final StepExecutionRepository stepExecutionRepository;
    final ProcessRepository processRepository;
    final LogMessageRepository logMessageRepository;
    final ProcessLockService processLockService;
    final MessageSubscriptionService messageSubscriptionService;
    final WorkflowMetrics workflowMetrics;

    /** What became of a message kept in the buffer that a step was to be completed with. */
    public enum Outcome {
        COMPLETED,
        /** The step moved on: the message is untouched. */
        NOT_WAITING,
        /** Another step has it. */
        TAKEN_BY_ANOTHER
    }

    /** A message kept in the buffer, to be taken in the same go as the step is completed. */
    public record KeptMessage(String id, java.util.function.BooleanSupplier claim) {
    }

    /** Completes the step if it is still waiting for this message; whether it did. */
    public boolean handle(CompleteMessageStepCommand command) {
        return handle(command, null) == Outcome.COMPLETED;
    }

    /** The same with a kept message: claimed once the step is known to be waiting for it, before anything changes. */
    public Outcome handle(CompleteMessageStepCommand command, KeptMessage kept) {
        var processId = stepExecutionRepository.findById(command.stepExecutionId())
                .orElseThrow().getProcessId();

        // Not skipped when the lock cannot be had: nothing re-scans for a message the way the
        // scheduler re-scans timers, so dropping it here would lose the message for good and leave
        // the step waiting forever. Failing makes the delivery come round again; doHandle is
        // idempotent under redelivery.
        var outcome = new java.util.concurrent.atomic.AtomicReference<Outcome>();
        try {
            ProcessLockService.runExclusivelyOrThrow(processLockService, processId, () -> outcome.set(doHandle(command, kept)));
        } catch (io.mateu.workflow.application.out.TooLargeToStoreException e) {
            // With what the message carries the process does not fit in the store, and never will: its step says so.
            if (stepTooLarge == null || !stepTooLarge.failed(command.stepExecutionId(), e)) {
                throw e;
            }
            return Outcome.COMPLETED;
        }
        return outcome.get();
    }

    /** Absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.StepTooLargeService stepTooLarge;

    private Outcome doHandle(CompleteMessageStepCommand command, KeptMessage kept) {
        // Re-read inside the lock to avoid TOCTOU: another pod (or a duplicate
        // delivery of the same message) may have already completed the step.
        var stepExecution = stepExecutionRepository.findById(command.stepExecutionId()).orElseThrow();

        if (!StepExecutionStatus.PENDING.equals(stepExecution.getStatus())) {
            return Outcome.NOT_WAITING;
        }

        var definedStep = pojoFromJson(stepExecution.getStepJson(), Step.class);
        // A WAIT_FOR_MESSAGE, or an HTTP_CALL / PUBLISH_EVENT waiting for the reply to its request —
        // read as the same wait. For HTTP_CALL the reply completes the step whether or not the worker
        // has reported the response yet; a report that comes later finds the step terminal and is ignored.
        var step = definedStep.messageWait();

        if (!definedStep.awaitsMessage() || stepExecution.getStartedAt() == null
                || !command.messageName().equals(step.messageName())) {
            return Outcome.NOT_WAITING;
        }

        var process = processRepository.findById(stepExecution.getProcessId()).orElseThrow();
        if (!MessageCorrelation.matches(step, process, command.correlationKey())) {
            return Outcome.NOT_WAITING;
        }

        if (kept != null) {
            if (!kept.claim().getAsBoolean()) {
                return Outcome.TAKEN_BY_ANOTHER;
            }
            stepExecution.takesMessage(kept.id());
        }

        // The message payload becomes process state before the step completes, so
        // successors already see it when the COMPLETED event steps the flow over.
        if (command.variables() != null && !command.variables().isEmpty()
                && io.mateu.workflow.domain.services.AbandonedBranchService.isOnALosingBranch(stepExecution.getStepId(),
                        stepExecutionRepository.findByProcessId(stepExecution.getProcessId()))) {
            // Its branch already lost an XOR join with compensateLosers: the payload stays on this run
            // instead of overwriting the winner's variables.
            stepExecution.recordOutput(command.variables());
        } else {
            process.updateVariables(command.variables());
            processRepository.save(process);
            stepExecution.keepOutputForCompensation(command.variables());
        }

        stepExecution.updateStatus(StepExecutionStatus.COMPLETED);
        stepExecutionRepository.save(stepExecution);

        // The message payload became process state above; a sibling WAIT_FOR_MESSAGE may
        // correlate on one of those variables. Rearm after saving this step, so the one
        // just completed is already out of the waiting set.
        messageSubscriptionService.rearm(process);

        workflowMetrics.stepExecutionFinished(stepExecution.getWorkflowDefinitionId(),
                StepExecutionStatus.COMPLETED,
                java.time.Duration.between(stepExecution.getStartedAt(), EngineClock.now()));

        logMessageRepository.save(new LogMessage(
                UUID.randomUUID().toString(),
                EngineClock.now(),
                stepExecution.getProcessId(),
                stepExecution.id(),
                MessageType.Info.name(),
                "Message '" + command.messageName() + "' correlated with key '" + command.correlationKey() + "'",
                "system"
        ));
        // The COMPLETED status change event drives the process forward centrally
        // (StepExecutionStatusUpdatedEventHandler → step over).
        return Outcome.COMPLETED;
    }

}
