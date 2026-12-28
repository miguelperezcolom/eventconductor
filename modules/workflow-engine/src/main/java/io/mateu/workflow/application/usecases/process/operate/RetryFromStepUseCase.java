package io.mateu.workflow.application.usecases.process.operate;

import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.application.out.LockService;
import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessUseCase;
import io.mateu.workflow.application.usecases.process.parentnotify.ChildProcesses;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessCommand;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.services.LockSections;
import io.mateu.workflow.dtos.events.integration.TaskCancellationRequested;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs a live process again from one of its steps — the reset of Temporal, the "move token" of an
 * instance modification: the step and every step downstream of it go back to the state they were
 * created in, and the flow runs from there. Upstream steps, and parallel branches that do not depend
 * on it, are left exactly as they are.
 *
 * <h2>What is reopened</h2>
 *
 * <p>The step and, transitively, every step that depends on it: whose preconditions name it (a link,
 * a JOIN's branch, a CHOICE's outgoing edge), or that is its on-timeout route — see
 * {@link ProcessOperationRules#downstreamOf}. A JOIN downstream waits again for the reopened branch
 * while its other branches stay completed; a CHOICE downstream decides again, from the variables as
 * they are now (its latch is released with its branches). Each reopened step gets a new dispatch
 * number, so a worker still answering for the abandoned attempt is dropped, not taken for the re-run's
 * result; a step still at a worker is told to stop, and a PROCESS step's running child is cancelled.
 *
 * <h2>When it is refused</h2>
 *
 * <p>See {@link ProcessOperationRules#planRetryFrom}: a process that is not RUNNING, PAUSED or ERROR;
 * a failed saga whose rollback is under way (once rolled back it is COMPENSATED or
 * COMPENSATION_FAILED, which are finished); a step that has not run yet, or is a compensation; another
 * failure the retry would not reopen; a step to reopen that is queued for a lock.
 *
 * <h2>The process afterwards</h2>
 *
 * <p>A failed process goes back to RUNNING, with {@code finished} cleared — which is what retracts its
 * failure from the analytics read model, as a retry or a restart does. A PAUSED one stays paused, the
 * reopened steps waiting for the resume.
 *
 * <h2>Loops and forEach</h2>
 *
 * <p>Planned over the process's current executions, as the orchestrator runs it. A loop step's
 * current pass is reopened and its {@code repeat}/{@code loopBack} condition decided again when it
 * completes; its earlier passes stay as history and still count against the loop's caps. A forEach is
 * reopened through its container: its iterations are discarded (those in flight told to stop) and it
 * evaluates its items afresh when it runs again — to re-run only the failed iterations, retry the
 * step instead.
 *
 * <h2>Locks</h2>
 *
 * <p>The definition's {@code processLock} is taken again the way a restart takes it: a failed process
 * gave it up when it failed, and the step-over gate re-acquires it (or queues the process) as soon as
 * the process is RUNNING. A step-level critical section is different, because the LOCK step that
 * opened it is upstream and is not re-run: when the reopened steps include work inside a section the
 * process no longer holds (its UNLOCK is reopened too, or there is none), the lock is taken again
 * here, without queueing. If someone else holds it by now, the retry point moves back to the section's
 * LOCK step, which re-runs and queues for the lock like any LOCK — the re-run never enters a critical
 * section without its lock. The section of a parallel branch the retry leaves alone waits at its LOCK
 * ({@link StepOverProcessUseCase#retakeLocks}) and goes on from where it was.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RetryFromStepUseCase {

    final ProcessRepository processRepository;
    final StepExecutionRepository stepExecutionRepository;
    final ProcessLockService processLockService;
    final DownstreamEventPublisher downstreamEventPublisher;
    final StepOverProcessUseCase stepOverProcessUseCase;
    final LockService lockService;
    final WorkflowMetrics workflowMetrics;
    final ProcessOperationRules rules;
    final OperatorAudit audit;
    final ObjectProvider<CancelProcessUseCase> cancelProcessUseCase;

    /** What a child's parent has to do with it being picked up; absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.usecases.process.parentnotify.PickUpChildService pickUpChildService;

    public void handle(RetryFromStepCommand command) {
        var childrenOf = new AtomicReference<List<String>>(List.of());
        ProcessLockService.runExclusivelyOrThrow(processLockService, command.processId(),
                () -> io.mateu.workflow.application.services.DeferredEvents.batch(() -> childrenOf.set(doHandle(command))));
        // After the lock, as the cancel cascade does: the children take their own locks.
        for (var stepExecutionId : childrenOf.get()) {
            ChildProcesses.of(processRepository, stepExecutionId).stream()
                    .filter(child -> !ChildProcesses.isFinished(child))
                    .forEach(child -> cancelProcessUseCase.getObject().handle(new CancelProcessCommand(child.getId())));
        }
    }

    /** @return the PROCESS step executions whose running children must now be cancelled */
    private List<String> doHandle(RetryFromStepCommand command) {
        var process = processRepository.findById(command.processId()).orElse(null);
        if (process == null) {
            log.warn("Retry from step: no process {} — ignoring", command.processId());
            return List.of();
        }
        var steps = stepExecutionRepository.findByProcess(process);
        ProcessOperationRules.RetryPlan plan;
        try {
            plan = rules.planRetryFrom(process, command.stepId(), steps);
        } catch (ProcessOperationRules.Refused refused) {
            audit.refused(process.getId(), null, OperatorAudit.RETRY_FROM_STEP, command.requestedBy(), command.reason(),
                    "retry from step " + command.stepId() + " of a " + process.getStatus() + " process: "
                            + refused.getMessage());
            return List.of();
        }

        var parentHolds = pickUpChildService == null ? null : pickUpChildService.pickUp(process, command.caller());
        if (parentHolds != null) {
            audit.refused(process.getId(), null, OperatorAudit.RETRY_FROM_STEP, command.requestedBy(), command.reason(),
                    "retry from step " + command.stepId() + " of a " + process.getStatus() + " process: "
                            + pickUpChildService.forTheLog(process, parentHolds));
            return List.of();
        }

        var reacquired = new ArrayList<String>();
        var movedBackTo = new ArrayList<String>();
        var givenBack = new ArrayList<LockService.Grant>();
        var current = io.mateu.workflow.domain.services.StepExecutions.current(steps);
        plan = withCriticalSections(process, plan, current, reacquired, movedBackTo, givenBack);
        if (ProcessStatus.ERROR.equals(process.getStatus())) {
            // A parallel branch the retry does not touch may have stopped inside a section too: it goes on from where
            // it is, so its LOCK waits for its lock again, without re-running anything of it.
            var reopenedIds = plan.stepIds();
            stepOverProcessUseCase.retake(LockSections.open(process, current).stream()
                    .filter(lock -> !reopenedIds.contains(lock.getStepId()))
                    .filter(lock -> !reacquired.contains(labelOf(lock, process))).toList(), process, current, List.of());
        }

        var reopened = new ArrayList<String>();
        var children = new ArrayList<String>();
        for (var stepExecution : plan.executions()) {
            if (isFresh(stepExecution)) {
                var fresh = stepExecution.getDispatchCount() == 0 ? null : ProcessOperationRules.stepOf(stepExecution);
                if (fresh != null && StepType.PROCESS.equals(fresh.type())) {
                    // Reset by a run-again that was cut short before it stopped the step's child.
                    children.add(stepExecution.getId());
                }
                continue;
            }
            if (stepExecution.getStatus().isInFlightAtAWorker()) {
                downstreamEventPublisher.publish(stepExecution.cancellation(),
                        stepExecution.topic());
                var step = ProcessOperationRules.stepOf(stepExecution);
                if (step != null && StepType.PROCESS.equals(step.type())) {
                    children.add(stepExecution.getId());
                }
            }
            if (stepExecution.isContainer()) {
                discardIterations(stepExecution, steps, children);
            }
            reopened.add(stepExecution.getStepId() + " (was " + stepExecution.getStatus() + ")");
            stepExecution.resetForRerun("Step " + stepExecution.getStepId() + " reset to run again from step "
                    + command.stepId());
            stepExecutionRepository.save(stepExecution);
        }

        var reopenedProcess = ProcessStatus.ERROR.equals(process.getStatus())
                ? process.withStatus(ProcessStatus.RUNNING).withFinished(null)
                : process;
        reopenedProcess = ProcessOperationRules.restartExpiredGroupClocks(reopenedProcess, plan.executions());
        reopenedProcess = reopenedProcess.withCompletionPercentage(
                completion(io.mateu.workflow.domain.services.StepExecutions.current(steps)));
        var operationId = processRepository.saveUnfinished(reopenedProcess, false);
        workflowMetrics.retryPerformed(process.getWorkflowDefinitionId(), WorkflowMetrics.RetryTrigger.MANUAL);

        var what = new StringBuilder("ran the process again from step ").append(command.stepId());
        if (!movedBackTo.isEmpty()) {
            what.append(" (moved back to LOCK step(s) ").append(movedBackTo)
                    .append(": their lock is held by another process, so the section re-runs and queues for it)");
        }
        what.append("; reopened ").append(reopened.isEmpty() ? "nothing" : String.join(", ", reopened));
        if (!reacquired.isEmpty()) {
            what.append("; re-took lock(s) ").append(String.join(", ", reacquired));
        }
        if (reopenedProcess != process && ProcessStatus.ERROR.equals(process.getStatus())) {
            what.append("; the process is running again");
        }
        audit.performed(reopenedProcess, null, OperatorAudit.RETRY_FROM_STEP, command.requestedBy(), command.reason(),
                what.toString());

        givenBack.forEach(grant -> stepOverProcessUseCase.wake(grant, "acquired"));
        if (!ProcessStatus.PAUSED.equals(reopenedProcess.getStatus())) {
            stepOverProcessUseCase.handle(new StepOverProcessCommand(process.getId()));
        }
        processRepository.operationFinished(process.getId(), operationId);
        return children;
    }

    /**
     * Makes sure the re-run never works inside a step-level critical section without its lock. For each
     * section opened by a LOCK step that is not reopened, and not closed by an UNLOCK that is not
     * reopened either, whose steps include reopened ones: take the lock again (reentrant, never queued).
     * When it is busy, reopen the LOCK step too — the section re-runs from its LOCK, which queues.
     *
     * <p>That may reopen work of a section looked at before, and left alone because its UNLOCK had run: they are all
     * looked at again, from the outer one, until nothing more is reopened.
     *
     * <p>When more than one LOCK runs again, their locks are given back, and taken when the flow gets there: with one of
     * them in hand while it queues for an earlier one, the process could be what the holder of that one waits for.
     *
     * @param givenBack who got a lock given back, to be woken once this process is stored
     */
    private ProcessOperationRules.RetryPlan withCriticalSections(Process process, ProcessOperationRules.RetryPlan plan,
                                                                 List<StepExecution> steps,
                                                                 List<String> reacquired, List<String> movedBackTo,
                                                                 List<LockService.Grant> givenBack) {
        var stepIds = new LinkedHashSet<>(plan.stepIds());
        // The outer lock first, as the flow takes them. And the process's own before any of them: with a section's
        // lock in hand while it queued for that one, it could be what the process that has it waits for.
        var locks = steps.stream().filter(se -> StepExecutionStatus.COMPLETED.equals(se.getStatus()))
                .filter(se -> {
                    var step = ProcessOperationRules.stepOf(se);
                    return step != null && StepType.LOCK.equals(step.type());
                })
                .sorted(Comparator.comparing(StepExecution::getFinishedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparingLong(StepExecution::getOrder)).toList();
        Boolean mayTakeLocks = null;
        var mine = new java.util.HashSet<String>();
        for (int i = 0; i < locks.size(); i++) {
            var lock = locks.get(i);
            if (stepIds.contains(lock.getStepId()) || mine.contains(lock.getId()) || closedOutside(lock, process, steps, stepIds)) {
                continue;
            }
            if (!LockSections.workInside(lock, stepIds, process, steps)) {
                continue;
            }
            var step = ProcessOperationRules.stepOf(lock);
            var key = LockSections.keyOf(step, lock, process);
            if (key == null) {
                continue;
            }
            if (mayTakeLocks == null) {
                mayTakeLocks = !ProcessStatus.ERROR.equals(process.getStatus()) || stepOverProcessUseCase.hasItsProcessLock(process);
            }
            if (mayTakeLocks && lockService.tryAcquire(LockSections.nameOf(step, lock), key, process.getId())
                    == LockService.Outcome.ACQUIRED) {
                mine.add(lock.getId());
            } else {
                stepIds.addAll(ProcessOperationRules.downstreamOf(lock.getStepId(), steps));
                movedBackTo.add(lock.getStepId());
                i = -1;
            }
        }
        var kept = locks.stream().filter(lock -> !stepIds.contains(lock.getStepId()))
                .filter(lock -> !closedOutside(lock, process, steps, stepIds)).map(lock -> labelOf(lock, process)).toList();
        locks.stream().filter(lock -> mine.contains(lock.getId()) && !stepIds.contains(lock.getStepId()))
                .map(lock -> labelOf(lock, process)).forEach(reacquired::add);
        var again = locks.stream().filter(lock -> stepIds.contains(lock.getStepId()) && !kept.contains(labelOf(lock, process))).toList();
        if (!movedBackTo.isEmpty() || again.stream().map(lock -> labelOf(lock, process)).distinct().count() > 1) {
            for (var lock : again) {
                var step = ProcessOperationRules.stepOf(lock);
                var key = LockSections.keyOf(step, lock, process);
                if (key != null) {
                    lockService.release(LockSections.nameOf(step, lock), key, process.getId()).ifPresent(givenBack::add);
                }
            }
        }
        if (stepIds.equals(plan.stepIds())) {
            return plan;
        }
        return new ProcessOperationRules.RetryPlan(Set.copyOf(stepIds),
                steps.stream().filter(se -> stepIds.contains(se.getStepId())).toList());
    }

    /** A reopened forEach starts over: its iterations are history, those in flight told to stop. */
    private void discardIterations(StepExecution container, List<StepExecution> steps, List<String> children) {
        for (var iteration : io.mateu.workflow.domain.services.StepExecutions.iterationsOf(container, steps)) {
            if (iteration.getStatus().isInFlightAtAWorker()) {
                downstreamEventPublisher.publish(iteration.cancellation(), iteration.topic());
            }
            if (iteration.getStatus().isInFlightAtAWorker()
                    || iteration.getStatus() == StepExecutionStatus.AWAITING_RETRY) {
                // Also while it waits to retry: an operator may have picked its failed child up meanwhile, and
                // the iterations to come start children of their own.
                var step = ProcessOperationRules.stepOf(iteration);
                if (step != null && StepType.PROCESS.equals(step.type())) {
                    children.add(iteration.getId());
                }
            }
            if (!iteration.getStatus().isTerminal()) {
                iteration.cancelQuietly();
            }
            iteration.supersede(StepExecution.LOOP_DISCARDED);
            stepExecutionRepository.save(iteration);
        }
    }

    /** Whether an UNLOCK of the same lock, not reopened, has already closed the section. */
    private static boolean closedOutside(StepExecution lock, Process process, List<StepExecution> steps, Set<String> reopened) {
        return LockSections.closed(lock, ProcessOperationRules.stepOf(lock), process,
                steps.stream().filter(se -> !reopened.contains(se.getStepId())).toList());
    }

    private static String labelOf(StepExecution lock, Process process) {
        var step = ProcessOperationRules.stepOf(lock);
        return LockSections.nameOf(step, lock) + "/" + LockSections.keyOf(step, lock, process);
    }

    /** A step that has never left the starting gate: nothing to reset. */
    private static boolean isFresh(StepExecution stepExecution) {
        return StepExecutionStatus.CREATED.equals(stepExecution.getStatus())
                && stepExecution.getStartedAt() == null
                && stepExecution.getAttemptCount() == 0;
    }

    /** Floored, as the status recompute floors it. */
    private static int completion(List<StepExecution> steps) {
        if (steps.isEmpty()) {
            return 0;
        }
        long completed = steps.stream().filter(se -> StepExecutionStatus.COMPLETED.equals(se.getStatus())).count();
        return (int) ((100L * completed) / steps.size());
    }
}
