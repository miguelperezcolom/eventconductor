package io.mateu.workflow.application.usecases.checktimeout.checksteptimeout;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.services.AutoRetryService;
import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.MessageType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

@Service
@RequiredArgsConstructor
@Slf4j
public class CheckStepTimeoutHandler {

    final StepExecutionRepository stepExecutionRepository;
    final LogMessageRepository logMessageRepository;
    final ProcessLockService processLockService;
    final WorkflowMetrics workflowMetrics;
    final AutoRetryService autoRetryService;

    public void handle(CheckStepTimeoutCommand command) {
        var processId = stepExecutionRepository.findById(command.stepExecutionId())
                .orElseThrow().getProcessId();

        if (!processLockService.runExclusively(processId, () -> doHandle(command))) {
            log.debug("Could not acquire lock for process {}, skipping timeout check", processId);
        }
    }

    private void doHandle(CheckStepTimeoutCommand command) {
        // Re-read inside the lock to avoid TOCTOU: another pod may have already updated the status
        var stepExecution = stepExecutionRepository.findById(command.stepExecutionId()).orElseThrow();

        if (!StepExecutionStatus.PENDING.equals(stepExecution.getStatus())
                && !StepExecutionStatus.RUNNING.equals(stepExecution.getStatus())) {
            return;
        }

        var step = pojoFromJson(stepExecution.getStepJson(), Step.class);

        var groupDeadline = step.type() == io.mateu.workflow.domain.aggregates.StepType.TIMER ? null
                : stepExecution.groupDeadline();
        if ((!step.hasTimeLimit() && groupDeadline == null) || stepExecution.getStartedAt() == null) {
            return;
        }

        var timeoutAt = stepExecution.currentDeadline();
        if (timeoutAt == null || EngineClock.now().isBefore(timeoutAt)) {
            return;
        }
        // Which limit was reached: its group's timeout, the step's timeout counted from the start, or its deadline.
        var byGroup = groupDeadline != null && !timeoutAt.isBefore(groupDeadline);
        var byTimeout = !byGroup && step.timeout() > 0
                && !timeoutAt.isBefore(stepExecution.getStartedAt().plus(step.timeout(), ChronoUnit.MILLIS));
        if (byGroup) {
            // The group's, not the step's: the group routes it (onTimeout), never the step's own on-timeout.
            stepExecution.markTimedOutByGroup();
        }

        // A deadline is a business moment, not a per-attempt budget: once reached, a retry would
        // start past it, so the step's retries are not spent on it. A group's timeout neither.
        if (!byGroup && step.type() == io.mateu.workflow.domain.aggregates.StepType.AGENT) stepExecution.holdAgent("TIMEOUT");
        else stepExecution.updateStatus(StepExecutionStatus.TIMEOUT, !byTimeout);
        // Parked for its retry in this same transaction when attempts remain, so the TIMEOUT is
        // never read as final in between (see AutoRetryService).
        boolean reviewHoldsRetry = stepExecutionRepository.findByProcessId(stepExecution.getProcessId()).stream()
                .anyMatch(execution -> execution.getStatus() == StepExecutionStatus.REVIEW_REQUIRED);
        if (!reviewHoldsRetry) autoRetryService.parkForRetryIfAttemptsLeft(stepExecution, !byTimeout);
        // The reason is written before the save: saving the TIMEOUT runs its consequences (the on-timeout
        // route, compensation, the process's end) synchronously in embedded mode, and whoever sees them must
        // find why. Under JPA both commit together; in memory and MongoDB the order is what readers see.
        logMessageRepository.save(new LogMessage(
                UUID.randomUUID().toString(),
                EngineClock.now(),
                stepExecution.getProcessId(),
                stepExecution.id(),
                MessageType.Error.name(),
                byGroup ? "Group '" + step.group() + "' timed out after " + Duration.ofMillis(step.groupSpec().timeout())
                        : byTimeout ? "Step timed out after " + Duration.ofMillis(step.timeout())
                        : "Step reached its deadline (" + step.deadline().describe() + ", due " + timeoutAt + ")",
                "system"
        ));
        stepExecutionRepository.save(stepExecution);

        workflowMetrics.stepExecutionFinished(stepExecution.getWorkflowDefinitionId(),
                StepExecutionStatus.TIMEOUT,
                Duration.between(stepExecution.getStartedAt(), EngineClock.now()));

        // Compensation (and the worker's cancellation) is handled centrally by
        // StepExecutionStatusUpdatedEventHandler when it receives the TIMEOUT status change event.
    }

}
