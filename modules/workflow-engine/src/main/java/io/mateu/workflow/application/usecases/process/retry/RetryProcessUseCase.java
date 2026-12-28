package io.mateu.workflow.application.usecases.process.retry;

import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessCommand;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.EnumSet;
import java.util.Set;

/**
 * Picks a stopped process up where it stopped: the steps that failed run again, the ones that
 * already succeeded are left alone.
 *
 * <p>Works from ERROR — a step exhausted its retries — and from CANCELLED, where an operator (or
 * a parent process) stopped everything in flight and now wants it to carry on. In the cancelled
 * case the steps to revive are the cancelled ones, which is every step that had not finished; in
 * the failed case, only the ones that actually failed.
 *
 * <p>Refuses anything else. Nothing in flight is safe to re-drive from the outside, and a
 * COMPLETED or COMPENSATED process is finished by a definition the engine treats as sticky. So is a
 * saga that is still rolling back (ERROR, its compensations running), or that was cancelled after its
 * rollback ran: what the failed steps would build on is being undone, or has been — see
 * {@link ProcessOperationRules#whyNotRevive}. The
 * check lives here rather than in the buttons because the list applies this to a whole selection,
 * and because the request also arrives from MCP and the REST API.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RetryProcessUseCase {

    /** Statuses a process can be picked up from. */
    private static final Set<ProcessStatus> RESUMABLE =
            EnumSet.of(ProcessStatus.ERROR, ProcessStatus.CANCELLED);

    /** What "where it stopped" means for a process that failed. */
    private static final Set<StepExecutionStatus> FAILED =
            EnumSet.of(StepExecutionStatus.ERROR, StepExecutionStatus.TIMEOUT);

    /** …and for one that was cancelled: everything that had not finished by then. */
    private static final Set<StepExecutionStatus> FAILED_OR_CANCELLED =
            EnumSet.of(StepExecutionStatus.ERROR, StepExecutionStatus.TIMEOUT,
                    StepExecutionStatus.CANCELLED);

    final ProcessRepository processRepository;
    final StepExecutionRepository stepExecutionRepository;
    final StepOverProcessUseCase stepOverProcessUseCase;
    final WorkflowMetrics workflowMetrics;
    final ProcessLockService processLockService;

    /** What a child's parent has to do with it being picked up; absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.usecases.process.parentnotify.PickUpChildService pickUpChildService;

    public void handle(RetryProcessCommand command) {
        // Under the process lock, like every other writer of the process: the status check and the
        // writes that follow it are one unit, so two retries of the same process cannot both revive
        // its steps, and the step-over that follows runs inside the same lock. A lock that cannot be
        // had fails rather than doing nothing silently — the requested event is redelivered.
        ProcessLockService.runExclusivelyOrThrow(processLockService, command.processId(),
                () -> io.mateu.workflow.application.services.DeferredEvents.batch(() -> doHandle(command)));
    }

    /** Whether a process in {@code status} can be retried: ERROR or CANCELLED. Shared with the REST API. */
    public static boolean acceptsFrom(ProcessStatus status) {
        return status != null && RESUMABLE.contains(status);
    }

    private void doHandle(RetryProcessCommand command) {
        var process = processRepository.findById(command.processId()).orElseThrow();
        if (!acceptsFrom(process.getStatus())) {
            log.warn("Process {} cannot be retried from status {} — ignoring",
                    process.getId(), process.getStatus());
            return;
        }

        var allExecutions = stepExecutionRepository.findByProcess(process);
        var held = ProcessOperationRules.whyNotRevive(process, allExecutions);
        if (held == null) {
            held = pickUpChildService == null
                    ? io.mateu.workflow.application.usecases.process.parentnotify.ChildProcesses.whyNotRevive(processRepository, process)
                    : pickUpChildService.whyNot(process, command.caller());
            if (held != null && pickUpChildService != null) {
                pickUpChildService.recordRefusal(process, null, io.mateu.workflow.application.usecases.process.operate.OperatorAudit.RETRY,
                        command.caller(), held);
            }
        }
        if (held != null) {
            log.warn("Process {} cannot be retried while it is {}: {} — ignoring",
                    process.getId(), process.getStatus(), held);
            return;
        }

        var revivable = ProcessStatus.CANCELLED.equals(process.getStatus())
                ? FAILED_OR_CANCELLED : FAILED;

        // The current execution of each step: a failed forEach is retried through its container, which
        // re-runs the failed iterations itself; a loop's earlier passes are history.
        var stepExecutions = io.mateu.workflow.domain.services.StepExecutions.current(allExecutions);
        if (allExecutions.stream().anyMatch(step -> step.getStatus() == StepExecutionStatus.REVIEW_REQUIRED)) return;
        var parentHolds = pickUpChildService == null ? null : pickUpChildService.pickUp(process, command.caller());
        if (parentHolds != null) {
            pickUpChildService.recordRefusal(process, null, io.mateu.workflow.application.usecases.process.operate.OperatorAudit.RETRY,
                    command.caller(), parentHolds);
            log.warn("Process {} cannot be retried: {} — ignoring", process.getId(), parentHolds);
            return;
        }
        // Without a transaction an earlier retry of this cancelled process may have revived its steps and not got
        // to the process: a cancel leaves no step CREATED, so one that is says so, and this retry finishes that one.
        boolean changed = ProcessStatus.CANCELLED.equals(process.getStatus()) && stepExecutions.stream()
                .anyMatch(stepExecution -> StepExecutionStatus.CREATED.equals(stepExecution.getStatus()));
        var revived = new java.util.ArrayList<io.mateu.workflow.domain.aggregates.StepExecution>();
        var byStepId = io.mateu.workflow.domain.services.StepGroups.byStepId(stepExecutions);
        for (var stepExecution : stepExecutions) {
            // A failure the flow already handled — a routed timeout, a failure its group recovered from —
            // is not where the process stopped: the flow went on down that route, and reviving the step
            // would run the path the failure closed beside it. Nor is a compensation whose fallback did its work.
            if (revivable.contains(stepExecution.getStatus()) && !ProcessOperationRules.alreadyHandled(stepExecution)
                    && !io.mateu.workflow.domain.services.StepGroups.fallbackCompleted(stepExecution, byStepId)) {
                stepExecution.updateStatus(StepExecutionStatus.CREATED);
                revived.add(stepExecution);
                changed = true;
            }
        }
        if (changed) {
            // It gave its locks up when it stopped: before anything else, the ones it needs to go on.
            stepOverProcessUseCase.retakeLocks(process, allExecutions, revived);
        }
        for (var stepExecution : revived) {
            if (StepExecutionStatus.CREATED.equals(stepExecution.getStatus())) { // not a LOCK sent back to wait, stored
                stepExecutionRepository.save(stepExecution);
            }
            workflowMetrics.retryPerformed(stepExecution.getWorkflowDefinitionId(),
                    WorkflowMetrics.RetryTrigger.MANUAL);
        }

        if (changed) {
            process = process.withStatus(ProcessStatus.RUNNING).withFinished(null);
            process = ProcessOperationRules.restartExpiredGroupClocks(process, revived);
            var operationId = processRepository.saveUnfinished(process, false);
            stepOverProcessUseCase.handle(new StepOverProcessCommand(process.getId()));
            processRepository.operationFinished(process.getId(), operationId);
        }
    }
}
