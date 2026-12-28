package io.mateu.workflow.application.usecases.process.restart;

import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessCommand;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.dtos.events.integration.TaskCancellationRequested;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Runs a stopped process again from the top: every step goes back to the state it was created in
 * and the process starts over, including the steps that had already succeeded.
 *
 * <p>The other half of {@link io.mateu.workflow.application.usecases.process.retry
 * .RetryProcessUseCase}, and the choice between them is an operator's to make. Picking up where it
 * failed is right when the failure was the environment — a worker that was down, a downstream
 * service that has since recovered. Starting over is right when the run itself was wrong, or when
 * the steps that succeeded left nothing behind that a second run would trip over.
 *
 * <h2>The same process, not a new one</h2>
 *
 * <p>It resets this instance rather than creating another, and that is not a shortcut: a process
 * carries a business key, the key is how the outside world refers to it, and creating a second
 * process under the same one is refused by design (see {@code CreateProcessUseCase}). The
 * definition it re-runs is the snapshot frozen into the process at birth, so a restart runs the
 * workflow this instance was created from even if the definition has since changed — the same
 * guarantee the instance had on its first run.
 *
 * <h2>The variables it starts from</h2>
 *
 * <p>Workers write variables back onto the process as it runs, so by the time it fails the
 * variables are the failed run's, not the ones it was given. Re-running from those would not be
 * "from the beginning": a guard reading a variable a later step wrote would take a branch on the
 * second run that it could not have taken on the first. The engine does keep the original,
 * though, without meaning to — the first step to start froze the process's variables as they were
 * then — so that is what this restores. A process whose first step never started has nothing to
 * restore and keeps what it has.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RestartProcessUseCase {

    /** Same statuses a retry accepts: a process that stopped, and did not finish. */
    private static final Set<ProcessStatus> RESTARTABLE =
            EnumSet.of(ProcessStatus.ERROR, ProcessStatus.CANCELLED);

    final ProcessRepository processRepository;
    final StepExecutionRepository stepExecutionRepository;
    final StepOverProcessUseCase stepOverProcessUseCase;
    final WorkflowMetrics workflowMetrics;
    final ProcessLockService processLockService;
    final DownstreamEventPublisher downstreamEventPublisher;

    /** What a child's parent has to do with it being picked up; absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.usecases.process.parentnotify.PickUpChildService pickUpChildService;

    public void handle(RestartProcessCommand command) {
        // Under the process lock, like every other writer of the process: the status check and the
        // writes that follow it are one unit, so two restarts of the same process cannot both reset
        // its steps, and the step-over that follows runs inside the same lock. A lock that cannot be
        // had fails rather than doing nothing silently — the requested event is redelivered.
        ProcessLockService.runExclusivelyOrThrow(processLockService, command.processId(),
                () -> io.mateu.workflow.application.services.DeferredEvents.batch(() -> doHandle(command)));
    }

    /** Whether a process in {@code status} can be restarted: ERROR or CANCELLED. Shared with the REST API. */
    public static boolean acceptsFrom(ProcessStatus status) {
        return status != null && RESTARTABLE.contains(status);
    }

    private void doHandle(RestartProcessCommand command) {
        var process = processRepository.findById(command.processId()).orElseThrow();
        if (!acceptsFrom(process.getStatus())) {
            log.warn("Process {} cannot be restarted from status {} — ignoring",
                    process.getId(), process.getStatus());
            return;
        }

        var stepExecutions = stepExecutionRepository.findByProcess(process);
        // A saga that rolls back, or rolled back, is not started over inside the same instance: its
        // compensations would be reset with everything else, in flight or not, and the undo they did lost
        // from the record. Nor is a run whose business key a later run took over, nor a child its parent
        // step has replaced with another.
        var held = io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules.whyNotRevive(process, stepExecutions);
        if (held == null) {
            held = pickUpChildService == null
                    ? io.mateu.workflow.application.usecases.process.parentnotify.ChildProcesses.whyNotRevive(processRepository, process)
                    : pickUpChildService.whyNot(process, command.caller());
            if (held != null && pickUpChildService != null) {
                pickUpChildService.recordRefusal(process, null, io.mateu.workflow.application.usecases.process.operate.OperatorAudit.RESTART,
                        command.caller(), held);
            }
        }
        if (held != null) {
            log.warn("Process {} cannot be restarted while it is {}: {} — ignoring",
                    process.getId(), process.getStatus(), held);
            return;
        }
        // An AGENT invocation under review, or still in flight, has an outcome only its runtime can give: a
        // restart would orphan it and dispatch a second one beside it (see ProcessOperationRules).
        var heldByAgent = io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules.agentUnderReview(stepExecutions);
        if (heldByAgent == null) {
            heldByAgent = io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules.agentInFlight(stepExecutions);
        }
        if (heldByAgent != null) {
            log.warn("Process {} cannot be restarted now: {} — ignoring", process.getId(), heldByAgent);
            return;
        }
        var parentHolds = pickUpChildService == null ? null : pickUpChildService.pickUp(process, command.caller());
        if (parentHolds != null) {
            pickUpChildService.recordRefusal(process, null, io.mateu.workflow.application.usecases.process.operate.OperatorAudit.RESTART,
                    command.caller(), parentHolds);
            log.warn("Process {} cannot be restarted: {} — ignoring", process.getId(), parentHolds);
            return;
        }
        var givenBack = stepOverProcessUseCase.giveBackItsSections(process, stepExecutions);
        // Read before resetting: the reset is what clears the startedAt this reads.
        var first = firstStarted(stepExecutions);
        var initialVariables = first == null ? null : first.getVariables();
        // What a restart is given is data, like what a start is: the engine's own names are not its to write.
        var startsWith = initialVariables == null ? null
                : io.mateu.workflow.domain.aggregates.Process.withoutReserved(initialVariables);
        if (startsWith != null && !startsWith.equals(process.getVariables())) {
            // Stored before any step is reset: without a transaction, a restart cut short and asked for again
            // could no longer read them from a step that had been reset.
            processRepository.save(process.withVariables(startsWith));
            // Flushed, so what is read back carries the version the save at the end must match.
            processRepository.flush();
            process = processRepository.findById(process.getId()).orElseThrow();
        }

        // The step they were read from goes last, for the same reason.
        var inOrder = new java.util.ArrayList<>(stepExecutions);
        if (first != null && inOrder.remove(first)) {
            inOrder.add(first);
        }
        for (var stepExecution : inOrder) {
            if (stepExecution.getStatus().isInFlightAtAWorker()) {
                // A sibling of the failed step may still be at a worker (a process goes to ERROR as
                // soon as one branch fails). Tell it to stop, as a cancel does; and since a worker
                // that does not honour cancellation can still answer, the reset below also moves
                // the step to a new dispatch, so that late answer is dropped rather than taken for
                // the re-run's result.
                downstreamEventPublisher.publish(stepExecution.cancellation(),
                        stepExecution.topic());
            }
            if (io.mateu.workflow.domain.services.StepExecutions.isCurrent(stepExecution)) {
                stepExecution.resetForRerun();
            } else {
                // A loop's earlier pass or a forEach iteration belongs to the run being thrown away:
                // kept as history, but discarded — it is neither the step's execution any more nor a
                // unit of work the saga would undo, and it no longer counts against a loop's cap.
                if (!stepExecution.getStatus().isTerminal()) {
                    stepExecution.cancelQuietly();
                }
                stepExecution.supersede(io.mateu.workflow.domain.aggregates.StepExecution.LOOP_DISCARDED);
            }
            stepExecutionRepository.save(stepExecution);
        }
        workflowMetrics.retryPerformed(process.getWorkflowDefinitionId(),
                WorkflowMetrics.RetryTrigger.MANUAL);

        var restarted = process
                .withStatus(ProcessStatus.RUNNING)
                .withFinished(null)
                .withCompletionPercentage(0);
        if (startsWith != null) {
            restarted = restarted.withVariables(startsWith);
        }
        var operationId = processRepository.saveUnfinished(restarted, false);

        log.info("Process {} restarted from the beginning: {} step execution(s) reset",
                process.getId(), stepExecutions.size());

        givenBack.forEach(grant -> stepOverProcessUseCase.wake(grant, "acquired"));
        stepOverProcessUseCase.handle(new StepOverProcessCommand(process.getId()));
        processRepository.operationFinished(process.getId(), operationId);
    }

    /**
     * The first step that started, or null when none ever did: {@code start} froze onto it the process
     * variables as they were when the process began.
     */
    private static StepExecution firstStarted(List<StepExecution> stepExecutions) {
        return stepExecutions.stream()
                // Not an iteration: its frozen variables carry its item laid over the process's.
                .filter(stepExecution -> stepExecution.getParentExecutionId() == null)
                .filter(stepExecution -> stepExecution.getStartedAt() != null)
                .min(Comparator.comparingLong(StepExecution::getOrder))
                .orElse(null);
    }
}
