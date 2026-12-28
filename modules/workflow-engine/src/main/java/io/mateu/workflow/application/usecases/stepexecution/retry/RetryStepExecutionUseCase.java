package io.mateu.workflow.application.usecases.stepexecution.retry;

import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessCommand;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class RetryStepExecutionUseCase {

    private static final java.util.Set<ProcessStatus> NOT_REVIVABLE = java.util.EnumSet.of(
            ProcessStatus.CANCELLED, ProcessStatus.COMPLETED,
            ProcessStatus.COMPENSATED, ProcessStatus.COMPENSATION_FAILED);

    final StepExecutionRepository stepExecutionRepository;
    final ProcessRepository processRepository;
    final StepOverProcessUseCase stepOverProcessUseCase;
    final WorkflowMetrics workflowMetrics;
    final ProcessLockService processLockService;

    /** What a child's parent has to do with it being picked up; absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.usecases.process.parentnotify.PickUpChildService pickUpChildService;

    public void handle(RetryStepExecutionCommand command) {
        var processId = stepExecutionRepository.findById(command.stepExecutionId()).orElseThrow()
                .getProcessId();
        // Under the process lock, like every other writer of the process: the step is re-read
        // inside it, so the status check, the revival and the step-over are one unit and cannot
        // interleave with the relay moving the same process. A lock that cannot be had fails
        // rather than doing nothing silently — the requested event is redelivered.
        ProcessLockService.runExclusivelyOrThrow(processLockService, processId,
                () -> io.mateu.workflow.application.services.DeferredEvents.batch(() -> doHandle(command)));
    }

    /** Whether a step execution in {@code status} can be retried: ERROR or TIMEOUT. Shared with the REST API. */
    public static boolean retriesStepFrom(StepExecutionStatus status) {
        return StepExecutionStatus.ERROR.equals(status) || StepExecutionStatus.TIMEOUT.equals(status);
    }

    /** Whether a step of a process in {@code status} can be retried: not once the process is finished. */
    public static boolean retriesStepOfProcessIn(ProcessStatus status) {
        return !NOT_REVIVABLE.contains(status);
    }

    private void doHandle(RetryStepExecutionCommand command) {
        var stepExecution = stepExecutionRepository.findById(command.stepExecutionId()).orElseThrow();
        if (stepExecution.isIteration()) {
            // An iteration is retried through its container: the container re-runs every failed or
            // cancelled iteration, each with a fresh retry budget, and keeps the completed ones.
            stepExecution = stepExecutionRepository.findById(stepExecution.getParentExecutionId()).orElseThrow();
        }

        if (!retriesStepFrom(stepExecution.getStatus())) {
            return;
        }

        var process = processRepository.findById(stepExecution.getProcessId()).orElseThrow();
        var executions = stepExecutionRepository.findByProcess(process);
        if (executions.stream().anyMatch(step ->
                step.getStatus() == StepExecutionStatus.REVIEW_REQUIRED)) return;
        if (!retriesStepOfProcessIn(process.getStatus())) {
            // Retrying a step must not revive a finished process: a cancelled one's other steps
            // are already CANCELLED and will never run, a rolled-back saga (COMPENSATED, or
            // COMPENSATION_FAILED half way) already undid what this step would build on, and a
            // COMPLETED one is over. Same refusal as RetryProcessUseCase for the last three.
            log.warn("Step execution {} of process {} cannot be retried while the process is {} — ignoring",
                    stepExecution.id(), process.getId(), process.getStatus());
            return;
        }

        // Nor a saga that is rolling back, nor a failure the flow already went on from: see the rules.
        var held = io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules
                .whyNotRetryStep(process, stepExecution, executions);
        if (held == null) {
            held = pickUpChildService == null
                    ? io.mateu.workflow.application.usecases.process.parentnotify.ChildProcesses.whyNotRevive(processRepository, process)
                    : pickUpChildService.whyNot(process, command.caller());
            if (held != null && pickUpChildService != null) {
                pickUpChildService.recordRefusal(process, stepExecution.getId(), io.mateu.workflow.application.usecases.process.operate.OperatorAudit.RETRY_STEP,
                        command.caller(), held);
            }
        }
        if (held != null) {
            log.warn("Step execution {} of process {} cannot be retried while the process is {}: {} — ignoring",
                    stepExecution.id(), process.getId(), process.getStatus(), held);
            return;
        }

        var parentHolds = pickUpChildService == null ? null : pickUpChildService.pickUp(process, command.caller());
        if (parentHolds != null) {
            pickUpChildService.recordRefusal(process, stepExecution.getId(), io.mateu.workflow.application.usecases.process.operate.OperatorAudit.RETRY_STEP,
                    command.caller(), parentHolds);
            log.warn("A step of process {} cannot be retried: {} — ignoring", process.getId(), parentHolds);
            return;
        }
        // The one in the list: the list is what the locks to take again are read from.
        var target = stepExecution.getId();
        stepExecution = executions.stream().filter(step -> step.getId().equals(target)).findFirst().orElse(stepExecution);
        stepExecution.updateStatus(StepExecutionStatus.CREATED);
        if (ProcessStatus.ERROR.equals(process.getStatus())) {
            // It gave its locks up when it failed: before anything else, the ones it needs to go on.
            stepOverProcessUseCase.retakeLocks(process, executions, java.util.List.of(stepExecution));
        }
        if (StepExecutionStatus.CREATED.equals(stepExecution.getStatus())) { // not a LOCK sent back to wait, stored
            stepExecutionRepository.save(stepExecution);
        }
        workflowMetrics.retryPerformed(stepExecution.getWorkflowDefinitionId(),
                WorkflowMetrics.RetryTrigger.MANUAL);

        String operationId = null;
        if (!ProcessStatus.PAUSED.equals(process.getStatus())) {
            // Reopened, like RetryProcessUseCase/RestartProcessUseCase: finished goes back to null,
            // which is what the analytics read model keys the retraction of the ERROR fact on
            // (CountedProcessRepository.reopened) and what the duration metrics measure up to.
            // A paused process stays paused: the revived step waits for the resume.
            var reopened = io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules
                    .restartExpiredGroupClocks(process.withStatus(ProcessStatus.RUNNING).withFinished(null),
                            java.util.List.of(stepExecution));
            operationId = processRepository.saveUnfinished(reopened, false);
        } else {
            var restarted = io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules
                    .restartExpiredGroupClocks(process, java.util.List.of(stepExecution));
            if (restarted != process) {
                processRepository.save(restarted);
            }
        }
        stepOverProcessUseCase.handle(new StepOverProcessCommand(process.getId()));
        processRepository.operationFinished(process.getId(), operationId);
    }
}
