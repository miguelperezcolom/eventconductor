package io.mateu.workflow.application.usecases.process.cancel;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.usecases.process.childcancel.CancelChildProcessService;
import io.mateu.workflow.application.usecases.process.parentnotify.NotifyParentStepService;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.dtos.events.integration.TaskCancellationRequested;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

@Service
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class CancelProcessUseCase {

    final ProcessRepository processRepository;
    final StepExecutionRepository stepExecutionRepository;
    final DownstreamEventPublisher downstreamEventPublisher;
    final WorkflowMetrics workflowMetrics;
    final NotifyParentStepService notifyParentStepService;
    final io.mateu.workflow.application.services.RecordProcessTraceService recordProcessTraceService;
    final CancelChildProcessService cancelChildProcessService;
    final ProcessLockService processLockService;
    // A provider: step-over reaches this use case back through the child-cancellation cascade.
    final org.springframework.beans.factory.ObjectProvider<StepOverProcessUseCase> stepOverProcessUseCase;

    /** What the locked part decided, for the cascade that runs after the lock is released. */
    private record Cancellation(Process cancelledProcess, List<StepExecution> cancelledSteps, boolean repeated,
                                String operationId) {
    }

    /** Ended by something a cancel must not overwrite: the flow's own end, or a saga rollback's. */
    private static final java.util.Set<ProcessStatus> NOT_CANCELLABLE = java.util.EnumSet.of(
            ProcessStatus.COMPLETED, ProcessStatus.COMPENSATED, ProcessStatus.COMPENSATION_FAILED);

    /**
     * Whether a process in {@code status} is cancelled by a request: anything but COMPLETED, COMPENSATED and
     * COMPENSATION_FAILED. Those three ended, and the last two say what a rollback left behind — CANCELLED
     * would erase that, and with it the refusal to revive a rolled-back saga. A process already CANCELLED is
     * accepted, because the request re-runs its (idempotent) cascade. Shared with the REST API, which
     * refuses the rest synchronously.
     *
     * <p>A process whose saga is <b>rolling back</b> (ERROR, its compensations running) is cancelled, and
     * the cancel stops the rollback where it is: the process ends COMPENSATION_FAILED, not CANCELLED —
     * partially rolled back is what it is, and the one status that says so.
     */
    public static boolean acceptsFrom(ProcessStatus status) {
        return !NOT_CANCELLABLE.contains(status);
    }

    public void handle(CancelProcessCommand command) {
        handle(command, false);
    }

    /**
     * Finishes a cancel that stored its process as ended and was cut short before the rest: stops the steps it did
     * not get to and runs its cascade.
     */
    public void finish(String processId) {
        handle(new CancelProcessCommand(processId), true);
    }

    private void handle(CancelProcessCommand command, boolean cutShort) {
        // This process's own read-check-write runs under its lock, like every other writer of it:
        // the cancel can no longer interleave with the relay moving the process (a step-over
        // dispatching a step the cancel just skipped, a stale version overwriting CANCELLED). A
        // lock that cannot be had fails rather than doing nothing silently.
        var outcome = new AtomicReference<Cancellation>();
        ProcessLockService.runExclusivelyOrThrow(processLockService, command.processId(),
                () -> outcome.set(cancelUnderLock(command, cutShort)));
        var cancellation = outcome.get();
        if (cancellation == null) {
            return;
        }
        // The cascade reaches OTHER processes — children through this very use case, the parent
        // through its step update — and each of those takes its own lock. Running it after this
        // one is released keeps a parent cancel and a child reporting back to its parent from
        // holding one lock each while waiting for the other's.
        for (var stepExecution : cancellation.cancelledSteps()) {
            // A cancelled PROCESS step must take its still-running child down with it
            // (which cascades into grandchildren through this very use case) — cancelled, not rolled
            // back: an operator's cancel does not undo what the process did, nor what its children did.
            cancelChildProcessService.stepCancelledWithItsProcess(stepExecution);
        }
        var cancelledProcess = cancellation.cancelledProcess();
        if (cancellation.repeated()) {
            // The trace was written (or lost) with the first cancel: it is a transition, not a state.
            notifyParentStepService.processHadReachedTerminalStatus(cancelledProcess);
            return;
        }
        // If this process is a child workflow, the PROCESS step of the parent that spawned
        // it cannot succeed any more — error it.
        notifyParentStepService.processReachedTerminalStatus(cancelledProcess);
        // The same moment, seen the other way: this is where the process's whole run is
        // finally known, so it is where it can be written out as a trace.
        recordProcessTraceService.processReachedTerminalStatus(cancelledProcess);
        processRepository.operationFinished(cancelledProcess.getId(), cancellation.operationId());
    }

    /**
     * Null when there is nothing to cancel: the process already finished. A process already
     * CANCELLED is not nothing: its cascade runs after its own commit, outside the lock, so a pod
     * that died in between left the children running and the parent step waiting — and the cancel
     * that is redelivered for it (or sent again by an operator) finds the process CANCELLED. The
     * cascade is idempotent (only children still running are cancelled, only a parent step still
     * waiting is failed), so it is simply run again.
     */
    private Cancellation cancelUnderLock(CancelProcessCommand command, boolean cutShort) {
        var process = processRepository.findById(command.processId()).orElseThrow();
        if (cutShort && !ProcessStatus.CANCELLED.equals(process.getStatus())
                && !ProcessStatus.COMPENSATION_FAILED.equals(process.getStatus())) {
            return null; // picked up again since: there is no cancel to finish
        }
        if (!acceptsFrom(process.getStatus()) && !ProcessStatus.COMPENSATION_FAILED.equals(process.getStatus())) {
            return null;
        }
        // COMPENSATION_FAILED is also where a cancel leaves a process it stopped mid-rollback, with the
        // same cascade after its commit: a redelivered cancel finds it so, and only re-runs the cascade.
        if (ProcessStatus.CANCELLED.equals(process.getStatus())
                || ProcessStatus.COMPENSATION_FAILED.equals(process.getStatus())) {
            // Without a transaction the first cancel may have stored the process and not all of its steps: those
            // are stopped now. A COMPENSATION_FAILED process gets here for other reasons too, with steps that are
            // the record of a rollback that failed, so its steps are only touched for a cancel known cut short.
            if (cutShort || ProcessStatus.CANCELLED.equals(process.getStatus())) {
                stopSteps(process);
                stepOverProcessUseCase.getObject().releaseLocksOf(process.getId());
            }
            var cancelledSteps = stepExecutionRepository.findByProcess(process).stream()
                    .filter(stepExecution -> StepExecutionStatus.CANCELLED.equals(stepExecution.getStatus()))
                    .toList();
            return new Cancellation(process, cancelledSteps, true, null);
        }

        var activeAgents = stepExecutionRepository.findByProcess(process).stream()
                .filter(step -> step.getInvocationId() != null && (step.getStatus().isInFlightAtAWorker()
                        || step.getStatus() == StepExecutionStatus.REVIEW_REQUIRED)).toList();
        if (!activeAgents.isEmpty()) {
            // Cancellation is a request until all dispatched effects have known outcomes.
            processRepository.save(process.withStatus(ProcessStatus.PAUSED).withPausedAt(EngineClock.now()));
            for (var agent : activeAgents) {
                if (agent.getStatus() != StepExecutionStatus.REVIEW_REQUIRED) agent.holdAgent("CANCELLED");
                stepExecutionRepository.save(agent);
            }
            return null;
        }

        // Mark the process CANCELLED first: the step-status events emitted below re-enter
        // the orchestration loop, which must see the process as cancelled and not
        // dispatch any still-CREATED step in the middle of the cancellation.
        //
        // A saga that is rolling back is stopped where it is, and says so: some of its steps are undone,
        // the rest are not and will not be (their compensations are cancelled below with everything
        // else). That is COMPENSATION_FAILED — recorded here, in one write, rather than CANCELLED first
        // and COMPENSATION_FAILED once the cancelled compensation's event is handled.
        boolean stopsARollback = io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules
                .rollingBack(process, stepExecutionRepository.findByProcess(process));
        var cancelledProcess = process.withStatus(stopsARollback ? ProcessStatus.COMPENSATION_FAILED : ProcessStatus.CANCELLED);
        // A cancelled process has ended: stamp when, as every other terminal transition does, so the
        // retention purge (counted from the end) and the duration metrics have something to count from.
        if (cancelledProcess.getFinished() == null) {
            cancelledProcess = cancelledProcess.withFinished(EngineClock.now());
        }
        var operationId = processRepository.saveUnfinished(cancelledProcess, true);
        if (stopsARollback) {
            log.warn("Saga rollback of process {} (definition {}) stopped by a cancel: it is partially rolled"
                            + " back, now COMPENSATION_FAILED, and needs manual resolution.",
                    process.getId(), process.getWorkflowDefinitionId());
            workflowMetrics.compensationFailed(process.getWorkflowDefinitionId());
        } else {
            workflowMetrics.processCancelled(process.getWorkflowDefinitionId(), WorkflowMetrics.durationOf(process));
        }

        var cancelledSteps = stopSteps(process);
        // A cancelled process holds no lock: free every one it holds (a LOCK step's, its definition's
        // processLock) and leave every queue it waits in, admitting the next waiter. Inside this
        // lock, with the cancel, so a wake that fails rolls the cancellation back with it and is
        // redelivered whole rather than leaving a granted waiter that nobody ever wakes. Not when stopping its steps
        // set what it still has to undo going, where events are handled at once: that took its locks again.
        if (!stepOverProcessUseCase.getObject().stillNeedsItsLocks(process.getId())) {
            stepOverProcessUseCase.getObject().releaseLocksOf(process.getId());
        }
        return new Cancellation(cancelledProcess, cancelledSteps, false, operationId);
    }

    /** Cancels every step of an ended process that has not ended itself; returns them. */
    private List<StepExecution> stopSteps(Process process) {
        var stepExecutions = stepExecutionRepository.findByProcess(process);
        var cancelledSteps = new ArrayList<StepExecution>();
        for (var stepExecution : stepExecutions) {
            if (!StepExecutionStatus.ERROR.equals(stepExecution.getStatus()) && !StepExecutionStatus.COMPLETED.equals(stepExecution.getStatus())
                    && !StepExecutionStatus.CANCELLED.equals(stepExecution.getStatus())
                    // A timeout the flow took its route from is history, as a failure is: CANCELLED, a retry of
                    // the cancelled process would run the step again beside that route.
                    && !io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules.alreadyHandled(stepExecution)) {
                if (stepExecution.getStatus().isInFlightAtAWorker()) {
                    downstreamEventPublisher.publish(stepExecution.cancellation(),
                            stepExecution.topic());
                }
                stepExecution.updateStatus(StepExecutionStatus.CANCELLED);
                stepExecutionRepository.save(stepExecution);
                cancelledSteps.add(stepExecution);
            }
        }
        return cancelledSteps;
    }
}
