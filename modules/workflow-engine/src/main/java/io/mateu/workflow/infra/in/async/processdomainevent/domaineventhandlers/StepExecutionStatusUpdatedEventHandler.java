package io.mateu.workflow.infra.in.async.processdomainevent.domaineventhandlers;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.services.AutoRetryService;
import io.mateu.workflow.application.usecases.process.childcancel.CancelChildProcessService;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessCommand;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase;
import io.mateu.workflow.application.usecases.process.update.ProcessStepExecutionUpdateCommand;
import io.mateu.workflow.application.usecases.process.update.ProcessUpdateStepExecutionUpdateUseCase;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.ddd.DomainEventHandler;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.services.CompensationService;
import io.mateu.workflow.dtos.events.domain.StepExecutionStatusChanged;
import io.mateu.workflow.dtos.events.integration.TaskCancellationRequested;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class StepExecutionStatusUpdatedEventHandler implements DomainEventHandler<StepExecutionStatusChanged>,
        io.mateu.workflow.application.usecases.process.resume.ResumedProcessDriver {

    final ProcessUpdateStepExecutionUpdateUseCase processUpdateStepExecutionUpdateUseCase;
    final StepOverProcessUseCase stepOverProcessUseCase;
    final StepExecutionRepository stepExecutionRepository;
    final ProcessRepository processRepository;
    final DownstreamEventPublisher downstreamEventPublisher;
    final WorkflowMetrics workflowMetrics;
    final CancelChildProcessService cancelChildProcessService;
    final CompensationService compensationService;
    final AutoRetryService autoRetryService;
    /** Pure, so a plain instance serves; not a constructor dependency, so hand-built handlers (tests) still compile. */
    io.mateu.workflow.domain.services.AbandonedBranchService abandonedBranchService =
            new io.mateu.workflow.domain.services.AbandonedBranchService();
    /** Pure, like the one above. */
    io.mateu.workflow.domain.services.GroupRecoveryService groupRecoveryService =
            new io.mateu.workflow.domain.services.GroupRecoveryService();

    /**
     * Tells a parent PROCESS step that this child's rollback ended. Not a constructor dependency, so
     * hand-built handlers (tests) still compile; absent, nobody is told (as before).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.usecases.process.parentnotify.NotifyParentStepService>
            notifyParentStepService;

    /** The statuses a parent PROCESS step is told of. */
    private static final java.util.Set<ProcessStatus> ENDED = java.util.Set.of(
            ProcessStatus.COMPLETED, ProcessStatus.ERROR, ProcessStatus.CANCELLED,
            ProcessStatus.COMPENSATED, ProcessStatus.COMPENSATION_FAILED);

    /** What a terminal process still holds that can never run now. */
    private static final java.util.Set<StepExecutionStatus> CANCELLABLE_AT_THE_END = java.util.Set.of(
            StepExecutionStatus.CREATED,
            StepExecutionStatus.PENDING,
            StepExecutionStatus.RUNNING,
            StepExecutionStatus.AWAITING_RETRY,
            StepExecutionStatus.WAITING_ON_LOCK);

    @Override
    public Class<? extends DomainEvent> eventClass() {
        return StepExecutionStatusChanged.class;
    }

    @Override
    public void handle(StepExecutionStatusChanged e) {
        var stepExecution = stepExecutionRepository.findById(e.stepExecutionId()).orElseThrow();
        if (stepExecution.getInvocationId() != null && (!java.util.Objects.equals(e.invocationId(), stepExecution.getInvocationId())
                || !e.status().name().equals(stepExecution.getStatus().name()))) return;
        if (TaskStatus.REVIEW_REQUIRED.equals(e.status())) {
            var reviewed = processRepository.findById(stepExecution.getProcessId()).orElseThrow();
            processRepository.save(reviewed.withStatus(ProcessStatus.PAUSED).withPausedAt(io.mateu.workflow.time.EngineClock.now()));
            if (stepExecution.getAgentHoldReason() != null)
                downstreamEventPublisher.publish(stepExecution.cancellation(),
                        stepExecution.topic());
            return;
        }
        // A parallel branch can report failure while an agent is under review. Hold the entire
        // saga before spending retries or starting compensations in any branch.
        var process = processRepository.findById(stepExecution.getProcessId()).orElseThrow();
        var executions = stepExecutionRepository.findByProcess(process);
        if (executions.stream().anyMatch(step -> step.getStatus() == StepExecutionStatus.REVIEW_REQUIRED)) return;

        boolean failure = TaskStatus.ERROR.equals(e.status()) || TaskStatus.TIMEOUT.equals(e.status());
        if (failure) {
            // The event says what the step was when it was emitted; only the step's status NOW says
            // whether the failure still stands. Events are delivered at least once, so a redelivered
            // ERROR/TIMEOUT can arrive after its retry already ran — the step is RUNNING again, or
            // COMPLETED — and acting on the event's status re-parked it and burned an attempt.
            var current = stepExecution.getStatus();
            boolean stillFailed = current.name().equals(e.status().name());
            // Already parked: the retry was decided where the failure was applied (AutoRetryService)
            // or by an earlier delivery of this same event.
            boolean awaitingRetry = StepExecutionStatus.AWAITING_RETRY.equals(current);

            // Cancel the worker for timed-out tasks regardless of whether we retry — but not once
            // the step has moved on: the cancellation is keyed by the step execution, so on a stale
            // event it would reach the retry's worker, not the one that timed out.
            if (TaskStatus.TIMEOUT.equals(e.status()) && (stillFailed || awaitingRetry)) {
                downstreamEventPublisher.publish(stepExecution.cancellation(),
                        stepExecution.topic());
            }
            if (awaitingRetry) {
                return;
            }

            if (stillFailed) {
                // Auto-retry for a failure applied outside the locked update/timeout paths (a step
                // that failed to start, a REPLY/PUBLISH_EVENT that could not be resolved, …): attempts
                // remaining → park the step in AWAITING_RETRY for a backoff delay.
                if (autoRetryService.parkForRetryIfAttemptsLeft(stepExecution, e.nonRetryable())) {
                    stepExecutionRepository.save(stepExecution);
                    return;
                }

                // Retries exhausted on a PROCESS step (ERROR from the worker pipeline or TIMEOUT
                // from the timeout scheduler — both saved before this event): its still-running
                // child process must be cancelled. Not done while retries remain, because a
                // retried PROCESS step re-attaches to the same running child.
                cancelChildProcessService.stepReachedTerminalStatus(stepExecution);
            }
            // Otherwise the event is stale: the recompute, rollback and step-over below derive
            // everything from persisted state, so running them again is harmless.
        }

        // The process's steps are loaded once and reused for the check above, the status recompute, the
        // group recovery and the saga rollback decision — none mutates the step set, so a single event
        // no longer reloads it four times over. What a failure did above may have, so there they are
        // read again. Step-over deliberately reloads under its own lock: it is the one
        // that dispatches, so it must read the authoritative view.
        var processId = stepExecution.getProcessId();
        if (failure || stepExecutionRepository.sharesInstances()) {
            executions = stepExecutionRepository.findByProcess(process);
        }

        // A failure in a parallel branch was held, including its retry decision, while an
        // agent needed review. Resume that decision before considering saga compensation.
        if (e.invocationId() != null && (e.status() == TaskStatus.RUNNING || e.status() == TaskStatus.COMPLETED)) {
            for (var deferred : executions) {
                if (autoRetryService.parkForRetryIfAttemptsLeft(deferred, deferred.isFailureNonRetryable())) {
                    stepExecutionRepository.save(deferred);
                }
            }
        }

        driveOn(processId, executions);
    }

    /**
     * What a resume runs: the failures that came in during the pause were only recorded (see
     * {@link #driveOn}), so this is where their group recovers, or their saga starts rolling back.
     */
    @Override
    public void processResumed(String processId) {
        driveOn(processId, stepExecutionRepository.findByProcess(processRepository.findById(processId).orElseThrow()));
    }

    private void driveOn(String processId, List<StepExecution> executions) {
        // Read as a value now: the memory store hands out the instance the drive below moves.
        var before = processRepository.findById(processId).orElseThrow().getStatus();
        drive(processId, executions);
        if (ENDED.contains(before)) {
            // Nothing below announces an end that was already stored, by an earlier delivery of this event
            // that may have failed before the parent was told.
            tellParentAgain(processId);
        }
    }

    private void tellParentAgain(String processId) {
        var notifier = notifyParentStepService == null ? null : notifyParentStepService.getIfAvailable();
        if (notifier == null) {
            return;
        }
        var process = processRepository.findById(processId).orElseThrow();
        if (ENDED.contains(process.getStatus())) {
            notifier.processHadReachedTerminalStatus(process);
        }
    }

    private void drive(String processId, List<StepExecution> executions) {
        executions = recompute(processId, executions);
        if (processRepository.findById(processId).orElseThrow().getStatus() == ProcessStatus.PAUSED) {
            // A paused process holds everything, the handling of a failure included: no group recovery,
            // no compensation and no cleanup starts until it is resumed — a rollback begun here ran on a
            // process that still read PAUSED, and ended it COMPENSATED under an operator who had only
            // paused it. The step-over holds the flow of a paused process by itself.
            stepOverProcessUseCase.handle(new StepOverProcessCommand(processId));
            return;
        }
        // A failed step group recovers before anything else moves: its live steps are cancelled and its
        // completed ones compensated, so the step-over below finds it recovered and starts its route.
        if (recoverGroups(processId, executions)) {
            executions = stepExecutionRepository.findByProcess(processRepository.findById(processId).orElseThrow());
            executions = recompute(processId, executions);
        }
        // Drive saga rollback before stepping the process over: a failed process starts (or
        // continues) compensating executed steps in reverse order here; step-over then just
        // sees the blocking error and holds the normal flow.
        advanceCompensation(processId, executions);
        stepOverProcessUseCase.handle(new StepOverProcessCommand(processId));
        // After the step-over, which is where an END or an XOR join is reached: clean up after the
        // branches the flow abandoned — in a process that did not fail (a failed one is rolled back).
        if (cleanUpAbandonedBranches(processId)) {
            stepOverProcessUseCase.handle(new StepOverProcessCommand(processId));
        }
    }

    /**
     * Applies {@link io.mateu.workflow.domain.services.GroupRecoveryService}: cancels what a failed step
     * group still has running or waiting, then starts at most one compensation of its completed steps (or the
     * fallback of one that failed).
     *
     * @param known the steps as the caller has just read them. They are enough to tell that no group has failed,
     *              which is nearly always: a failure they do not show yet has its own event. Once one has, the
     *              steps are read again, since another event may have started one of them meanwhile.
     * @return whether anything changed, so the caller reads the steps again
     */
    private boolean recoverGroups(String processId, List<StepExecution> known) {
        if (!stepExecutionRepository.sharesInstances()
                && io.mateu.workflow.domain.services.StepGroups.failures(
                        io.mateu.workflow.domain.services.StepExecutions.current(known)).isEmpty()) {
            return false;
        }
        boolean changed = false;
        for (int round = 0; round < 3; round++) {
            var process = processRepository.findById(processId).orElseThrow();
            var executions = stepExecutionRepository.findByProcess(process);
            var plan = groupRecoveryService.decide(process, executions);
            if (plan.isEmpty()) {
                return changed;
            }
            changed = true;
            if (!plan.toCancel().isEmpty()) {
                for (var execution : plan.toCancel()) {
                    if (execution.getStatus().isInFlightAtAWorker()) {
                        downstreamEventPublisher.publish(execution.cancellation(),
                                execution.topic());
                    }
                    if (execution.isContainer()) {
                        for (var iteration : io.mateu.workflow.domain.services.StepExecutions.iterationsOf(execution, executions)) {
                            if (iteration.getStatus() == StepExecutionStatus.CREATED || iteration.getStatus().keepsTheProcessInFlight()) {
                                if (iteration.getStatus().isInFlightAtAWorker()) {
                                    downstreamEventPublisher.publish(iteration.cancellation(), iteration.topic());
                                }
                                iteration.cancelQuietly();
                                cancelChildProcessService.rollBackChildrenOf(iteration,
                                        "its group '" + plan.groupId() + "' in " + execution.getProcessId() + " failed");
                                stepExecutionRepository.save(iteration);
                            }
                        }
                    }
                    if (execution.getStatus() == StepExecutionStatus.CREATED) {
                        // Never started: nothing to tell a worker or a child, and nothing to announce.
                        execution.cancelQuietly();
                    } else {
                        execution.logInfo("Step " + execution.getStepId() + " cancelled: its group '" + plan.groupId()
                                + "' failed, and is being compensated before it routes on.");
                        execution.updateStatus(StepExecutionStatus.CANCELLED);
                        cancelChildProcessService.rollBackChildrenOf(execution,
                                "its group '" + plan.groupId() + "' in " + execution.getProcessId() + " failed");
                    }
                    stepExecutionRepository.save(execution);
                }
                continue;
            }
            if (plan.fallback() != null) {
                var fallback = plan.fallback();
                fallback.logInfo("Started: a compensation of group '" + plan.groupId() + "' failed, and this is its fallback.");
                if (!startFallback(process, fallback, executions)) {
                    continue;
                }
                log.info("Process {}: a compensation of group '{}' failed; running its fallback {}.",
                        processId, plan.groupId(), fallback.getStepId());
                return true;
            }
            var units = plan.units();
            var run = startCompensationRun(process, plan.compensation(), plan.runsAgain(), units, null);
            if (run == null) {
                continue;
            }
            log.info("Process {}: group '{}' failed; compensating {} run(s) of step {}.",
                    processId, plan.groupId(), units.size(), units.get(0).getStepId());
            workflowMetrics.compensationTriggered(run.getWorkflowDefinitionId());
            return true;
        }
        return changed;
    }

    /**
     * Applies {@link io.mateu.workflow.domain.services.AbandonedBranchService}: cancels the losing
     * branches of an XOR join that abandons them, then starts at most one cleanup compensation.
     *
     * @return whether a cleanup was started, so the caller steps the process over to dispatch it
     */
    private boolean cleanUpAbandonedBranches(String processId) {
        for (int round = 0; round < 2; round++) {
            var process = processRepository.findById(processId).orElseThrow();
            if (!io.mateu.workflow.domain.services.AbandonedBranchService.mayCleanUp(process)) {
                return false; // told by the process alone: its steps are not read for it
            }
            var executions = stepExecutionRepository.findByProcess(process);
            var plan = abandonedBranchService.decide(process, executions);
            if (plan.isEmpty()) {
                return false;
            }
            if (!plan.toCancel().isEmpty()) {
                for (var execution : plan.toCancel()) {
                    if (execution.getStatus().isInFlightAtAWorker()) {
                        downstreamEventPublisher.publish(execution.cancellation(),
                                execution.topic());
                    }
                    if (execution.isContainer()) {
                        for (var iteration : io.mateu.workflow.domain.services.StepExecutions.iterationsOf(execution, executions)) {
                            if (iteration.getStatus() == StepExecutionStatus.CREATED || iteration.getStatus().keepsTheProcessInFlight()) {
                                if (iteration.getStatus().isInFlightAtAWorker()) {
                                    downstreamEventPublisher.publish(iteration.cancellation(), iteration.topic());
                                }
                                iteration.cancelQuietly();
                                stepExecutionRepository.save(iteration);
                            }
                        }
                    }
                    execution.logInfo("Step " + execution.getStepId() + " cancelled: its branch lost an XOR join "
                            + "that abandons the other branches (compensateLosers).");
                    execution.updateStatus(StepExecutionStatus.CANCELLED);
                    // A losing PROCESS step's child is undone with the rest of its branch — before the
                    // save that announces the cancellation (see rollBackLiveChildren).
                    var reason = "its branch in " + execution.getProcessId() + " lost an XOR join with compensateLosers";
                    if (execution.isContainer()) {
                        for (var iteration : io.mateu.workflow.domain.services.StepExecutions.iterationsOf(execution, executions)) {
                            cancelChildProcessService.rollBackChildrenOf(iteration, reason);
                        }
                    }
                    cancelChildProcessService.rollBackChildrenOf(execution, reason);
                    stepExecutionRepository.save(execution);
                }
                continue;
            }
            var cleanup = plan.cleanup();
            var units = cleanup.units();
            var run = startCompensationRun(process, cleanup.compensation(), cleanup.runsAgain(), units,
                    started -> started.markCleanup(cleanup.reason()));
            if (run == null) {
                continue;
            }
            log.info("Process {}: compensating {} run(s) of step {} left by an abandoned branch ({}).",
                    process.getId(), units.size(), units.get(0).getStepId(), cleanup.reason());
            workflowMetrics.compensationTriggered(run.getWorkflowDefinitionId());
            return true;
        }
        return false;
    }

    /**
     * Advances process-level saga rollback. When the process has finally failed, the
     * compensations of every executed compensable step run sequentially in reverse execution
     * order: the failing event starts the first (latest-executed) compensation, and each
     * compensation's own completion event starts the next. Called on every terminal event and
     * kept idempotent by deriving the next action purely from persisted state
     * ({@link CompensationService}), so redelivery and restarts are safe.
     */
    private void advanceCompensation(String processId, List<StepExecution> executions) {
        // Reload the process (not the steps): the status recompute just saved it, so a fresh read
        // carries the current @Version — reusing the pre-update snapshot here would save a stale
        // version and trip optimistic locking. The step list is unchanged, so it is reused.
        var process = processRepository.findById(processId).orElseThrow();
        if (!process.isRollbackRequested() && compensationService.rollsBack(process, executions)) {
            // A rollback undoes the children too: a child process still running under a PROCESS step
            // is cut short and rolled back (not left to finish for a saga that is already undoing),
            // and this rollback ends only once theirs has.
            rollBackLiveChildren(executions);
        }
        var decision = compensationService.decide(process, executions);
        if ((decision.outcome() == CompensationService.Outcome.DONE
                || decision.outcome() == CompensationService.Outcome.FAILED)
                && childStillRollingBack(executions)) {
            // Its own compensations are done, but a child it cut short is still undoing its work: the
            // process ends when that child does, which wakes it (see wakeParentOf).
            return;
        }
        if (decision.outcome() == CompensationService.Outcome.DONE && childRollbackFailed(executions)) {
            markCompensationFailed(process, executions);
            wakeParentOf(process);
            return;
        }
        if (decision.outcome() == CompensationService.Outcome.RUN
                || decision.outcome() == CompensationService.Outcome.RUN_AGAIN) {
            if (waitsForTheLocksToUndoUnder(processId, executions, decision)) {
                return; // it is woken when it is given the one it queues for
            }
            process = processRepository.findById(processId).orElseThrow();
        }
        switch (decision.outcome()) {
            case RUN -> {
                // The compensation step is a regular StepExecution created at process-start
                // time (CREATED); start() dispatches it. Only one is ever in flight, so the
                // reverse-order chain advances one completion at a time.
                var compensation = decision.next();
                if (decision.isMultiUnit()) {
                    // Several completed runs to undo — a forEach's iterations, a loop's passes: the
                    // compensation runs once per run, newest first, each seeing the run it undoes
                    // (its item and index, and what it reported). The step-over below starts the first.
                    if (startCompensationRun(process, compensation, false, decision.units(), null) == null) {
                        return;
                    }
                } else if (decision.isSingleWithOutput()) {
                    if (startCompensationRun(process, compensation, false, decision.units(),
                            StepExecution::reportToProcess) == null) {
                        return;
                    }
                } else if (decision.units().isEmpty()) {
                    if (!startFallback(process, compensation, executions)) {
                        return;
                    }
                } else {
                    if (!startOnce(process, compensation)) {
                        return;
                    }
                }
                workflowMetrics.compensationTriggered(compensation.getWorkflowDefinitionId());
            }
            case RUN_AGAIN -> runCompensationAgain(process, decision);
            case DONE -> {
                markCompensated(process, executions);
                wakeParentOf(process);
            }
            // A compensation step itself failed (its own retries exhausted): the rollback cannot go
            // on. This must NOT fall into the do-nothing bucket — that left the process ERROR and
            // half-rolled-back with no terminal state, no metric and no alert, which for a saga is
            // worse than not rolling back at all. Record the distinct COMPENSATION_FAILED terminal.
            case FAILED -> {
                markCompensationFailed(process, executions);
                wakeParentOf(process);
            }
            case NONE, WAITING -> { /* nothing to start now */ }
        }
    }

    private boolean waitsForTheLocksToUndoUnder(String processId, List<StepExecution> executions,
                                             CompensationService.Decision decision) {
        var waits = new boolean[1];
        underLock(processId, () -> waits[0] = stepOverProcessUseCase.waitsForTheLocksToUndoUnder(processId, executions,
                decision.units().isEmpty() ? null : decision.units().get(0)));
        return waits[0];
    }

    /**
     * Undoes runs that completed after the compensation of their step was decided — forEach iterations,
     * or steps on a parallel branch, that the engine had cancelled and whose work won the race (see
     * {@code UpdateStepExecutionUseCase#isLateCompletionOfACancelledRun}) — and the runs of a step whose
     * compensation it shares with another step, which that compensation has undone first. The compensation's
     * execution is history now: a new pass of it runs once per such run, newest first, exactly like
     * the first run did for the others. A process the rollback had already left COMPENSATED is
     * rolling back again until that pass is done, so it goes back to ERROR; the pass ends it
     * COMPENSATED (or COMPENSATION_FAILED) as any rollback ends.
     */
    private void runCompensationAgain(Process process, CompensationService.Decision decision) {
        var units = decision.units();
        var again = startCompensationRun(process, decision.next(), true, units, null);
        if (again == null) {
            return;
        }
        if (ProcessStatus.COMPENSATED.equals(process.getStatus())
                || ProcessStatus.COMPENSATION_FAILED.equals(process.getStatus())) {
            processRepository.save(process.withStatus(ProcessStatus.ERROR));
        }
        log.info("Process {}: {} run(s) of step {} are not undone by the runs of {} so far (they completed after"
                        + " being cancelled, or the compensation is shared with another step); compensating them too.",
                process.getId(), units.size(), units.get(0).getStepId(), again.getStepId());
        workflowMetrics.compensationTriggered(again.getWorkflowDefinitionId());
    }

    /** Live: still waiting on its child process. */
    private static final java.util.Set<StepExecutionStatus> WAITING_ON_A_CHILD = java.util.Set.of(
            StepExecutionStatus.PENDING, StepExecutionStatus.RUNNING, StepExecutionStatus.AWAITING_RETRY);

    /**
     * Cancels the PROCESS steps (and forEach iterations over PROCESS) still waiting on a child, and
     * rolls their children back. Idempotent: what it cancelled is no longer waiting the next time.
     */
    private void rollBackLiveChildren(List<StepExecution> executions) {
        for (var execution : executions) {
            if (!WAITING_ON_A_CHILD.contains(execution.getStatus()) || execution.isContainer()
                    || !isProcessStep(execution)) {
                continue;
            }
            execution.logInfo("Step " + execution.getStepId() + " cancelled: its process is rolling back, "
                    + "so the child process it started is rolled back too.");
            if (execution.isIteration()) {
                execution.cancelQuietly();
            } else {
                execution.updateStatus(StepExecutionStatus.CANCELLED);
            }
            // The child first, the save second: saving announces the cancellation, and the rollback
            // that event drives must already find the child rolling back, or it could end without it.
            cancelChildProcessService.rollBackChildrenOf(execution,
                    "its parent " + execution.getProcessId() + " is rolling back");
            stepExecutionRepository.save(execution);
        }
    }

    /** The children this process cut short and asked to roll back. */
    private List<Process> rolledBackChildren(List<StepExecution> executions) {
        var children = new java.util.ArrayList<Process>();
        for (var execution : executions) {
            if (execution.getStatus() == StepExecutionStatus.CANCELLED && !execution.isContainer()
                    && isProcessStep(execution)) {
                io.mateu.workflow.application.usecases.process.parentnotify.ChildProcesses
                        .of(processRepository, execution.getId()).stream()
                        .filter(Process::isRollbackRequested)
                        .forEach(children::add);
            }
        }
        return children;
    }

    private boolean childStillRollingBack(List<StepExecution> executions) {
        return rolledBackChildren(executions).stream()
                .anyMatch(child -> child.getStatus() == ProcessStatus.ERROR || child.getStatus() == ProcessStatus.RUNNING
                        || child.getStatus() == ProcessStatus.PENDING || child.getStatus() == ProcessStatus.PAUSED);
    }

    private boolean childRollbackFailed(List<StepExecution> executions) {
        return rolledBackChildren(executions).stream()
                .anyMatch(child -> child.getStatus() == ProcessStatus.COMPENSATION_FAILED);
    }

    /**
     * A child the engine rolled back has finished doing so: its parent's rollback may have been waiting
     * for exactly that (see advanceCompensation), so the parent is looked at again.
     */
    private void wakeParentOf(Process process) {
        if (!process.isRollbackRequested() || process.getParentStepExecutionId() == null) {
            return;
        }
        stepExecutionRepository.findById(process.getParentStepExecutionId()).ifPresent(parentStep -> {
            if (parentStep.getStatus() == StepExecutionStatus.AWAITING_RETRY) {
                return; // it is not being undone: it starts its next child when its backoff ends
            }
            parentStep.announceStatusAgain();
            stepExecutionRepository.save(parentStep);
        });
    }

    private static boolean isProcessStep(StepExecution execution) {
        if (execution.getStepJson() == null || !execution.getStepJson().contains("PROCESS")) {
            return false;
        }
        try {
            var step = io.mateu.core.infra.JsonSerializer.pojoFromJson(execution.getStepJson(),
                    io.mateu.workflow.domain.aggregates.Step.class);
            return io.mateu.workflow.domain.aggregates.StepType.PROCESS.equals(step.type());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static List<String> idsOf(List<io.mateu.workflow.domain.aggregates.StepExecution> units) {
        return units.stream().map(io.mateu.workflow.domain.aggregates.StepExecution::getId).toList();
    }

    /**
     * The per-process lock. Not a constructor dependency, so hand-built handlers (tests) still compile; absent, the
     * writes below run without it, as before.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.out.ProcessLockService processLockService;

    /**
     * Starts a compensation run over {@code units}: the container (a new pass of {@code compensation} when
     * {@code runsAgain} or when it has run before, which supersedes it) and then one iteration per unit, all under
     * the process lock and as one batch of writes. Under the lock, a step-over never sees the container without its iterations unless a write
     * failed; then it adds the missing ones (see {@code WorkflowOrchestrationService#addMissingIterations}), and the
     * container goes first so that a failure always leaves that case, never iterations of a run that was not stored.
     * With JPA the lock is a transaction, and the writes land together or not at all.
     *
     * @return the started run; null when {@code compensation} changed since it was decided (another delivery started
     * it), and nothing was written
     */
    private StepExecution startCompensationRun(io.mateu.workflow.domain.aggregates.Process process,
                                               StepExecution compensation, boolean runsAgain, List<StepExecution> units,
                                               java.util.function.Consumer<StepExecution> mark) {
        var started = new StepExecution[1];
        failingWhatDoesNotFit(process.getId(), compensation, () -> underLock(process.getId(), () -> {
            var stored = stepExecutionRepository.findById(compensation.getId()).orElse(null);
            if (alreadyStarted(stored, runsAgain)) {
                return;
            }
            var run = compensation;
            // One that was cancelled half way, or failed, and then brought back: its iterations are of the units it
            // was given then. The ones it did are undone (see CompensationService), and the others are these units.
            if (runsAgain || run.compensatedStepId() != null) {
                run.supersede(null);
                stepExecutionRepository.save(run);
                renewFallbackOf(run);
                run = StepExecution.nextPassOf(run);
            }
            run.beginIterations(process, units.size(), units.get(0).getStepId(), idsOf(units));
            if (mark != null) {
                mark.accept(run);
            }
            stepExecutionRepository.save(run);
            for (int i = 0; i < units.size(); i++) {
                stepExecutionRepository.save(StepExecution.iterationOf(run, run.getStepJson(), i,
                        io.mateu.workflow.domain.services.StepExecutions.compensationScope(units.get(i), run), units.get(i).getItemLabel()));
            }
            started[0] = run;
        }));
        return started[0];
    }

    /** A compensation about to run again whose fallback ran for its last pass gets a fresh one, should this pass fail too. */
    private void renewFallbackOf(StepExecution compensation) {
        var current = io.mateu.workflow.domain.services.StepExecutions.current(
                stepExecutionRepository.findByProcessId(compensation.getProcessId()));
        var fallback = io.mateu.workflow.domain.services.StepGroups.fallbackOf(compensation,
                io.mateu.workflow.domain.services.StepGroups.byStepId(current));
        if (fallback == null) {
            // Superseded for this same pass, and the engine stopped before storing the fresh one.
            var step = io.mateu.core.infra.JsonSerializer.pojoFromJson(compensation.getStepJson(),
                    io.mateu.workflow.domain.aggregates.Step.class);
            fallback = !step.hasCompensationFallback() ? null
                    : io.mateu.workflow.domain.services.StepExecutions.leftWithoutNextPass(step.onErrorStepId(),
                            stepExecutionRepository.findByProcessId(compensation.getProcessId()));
        }
        if (fallback == null || fallback.getStatus() != StepExecutionStatus.COMPLETED) {
            return;
        }
        fallback.supersede(null);
        stepExecutionRepository.save(fallback);
        stepExecutionRepository.save(StepExecution.nextPassOf(fallback));
    }

    /**
     * Whether another delivery started this compensation since it was decided. Judged on what it must be to start —
     * never run, or finished when it is to run again — and not against the execution in hand: MongoDB and memory
     * give both deliveries the same instance, which always equals itself, and the compensation ran twice.
     */
    private boolean alreadyStarted(StepExecution stored, boolean runsAgain) {
        if (stored != null && stored.isSuperseded() && runsAgain) {
            // Unless the engine stopped between superseding it and storing the pass that replaces it.
            return io.mateu.workflow.domain.services.StepExecutions.leftWithoutNextPass(stored.getStepId(),
                    stepExecutionRepository.findByProcessId(stored.getProcessId())) == null;
        }
        return stored != null && (stored.isSuperseded()
                || (runsAgain ? !stored.getStatus().isTerminal() : stored.getStatus() != StepExecutionStatus.CREATED));
    }

    /**
     * Starts the fallback of a compensation that failed, once, giving it what the failed run was given: the
     * booking it could not cancel, not the last one the process holds. Whether it started it.
     */
    private boolean startFallback(Process process, StepExecution fallback, List<StepExecution> executions) {
        var unit = io.mateu.workflow.domain.services.StepGroups.failedUnitFor(fallback, executions);
        if (unit == null) {
            return startOnce(process, fallback);
        }
        return startCompensationRun(process, fallback, false, List.of(unit), StepExecution::reportToProcess) != null;
    }

    /** Starts {@code execution}, a step only the engine starts, unless another delivery did; whether it started it. */
    private boolean startOnce(Process process, StepExecution execution) {
        var started = new boolean[1];
        failingWhatDoesNotFit(process.getId(), execution, () -> underLock(process.getId(), () -> {
            if (alreadyStarted(stepExecutionRepository.findById(execution.getId()).orElse(null), false)) {
                return;
            }
            stepOverProcessUseCase.startOnItsOwn(process, execution);
            started[0] = true;
        }));
        return started[0];
    }

    /** Absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.StepTooLargeService stepTooLarge;

    /** Starting {@code execution} fails it when what it is given does not fit in the store: what is undone says so. */
    private void failingWhatDoesNotFit(String processId, StepExecution execution, Runnable start) {
        try {
            start.run();
        } catch (io.mateu.workflow.application.out.TooLargeToStoreException e) {
            // Moved in place, and never written.
            stepExecutionRepository.forget(stepExecutionRepository.findByProcessId(processId).stream()
                    .map(StepExecution::getId).toList());
            if (stepTooLarge == null || !stepTooLarge.failed(execution.getId(), e)) {
                throw e;
            }
        }
    }

    private void underLock(String processId, Runnable action) {
        Runnable writes = () -> io.mateu.workflow.application.services.DeferredEvents.batch(action);
        if (processLockService == null) {
            writes.run();
        } else {
            io.mateu.workflow.application.out.ProcessLockService.runExclusivelyOrThrow(processLockService, processId, writes);
        }
    }

    /**
     * Recomputes the process's status from its steps. A store that shares its instances lets this thread see steps a
     * step-over on another one is still moving: an END that compensates read as completed before its process was
     * marked for rollback, and COMPLETED is final. There, the steps are read when nobody is moving them.
     */
    private List<StepExecution> recompute(String processId, List<StepExecution> executions) {
        if (!stepExecutionRepository.sharesInstances()) {
            processUpdateStepExecutionUpdateUseCase.handle(new ProcessStepExecutionUpdateCommand(processId), executions);
            return executions;
        }
        var settled = new java.util.concurrent.atomic.AtomicReference<List<StepExecution>>();
        underLock(processId, () -> {
            settled.set(stepExecutionRepository.findByProcessId(processId));
            processUpdateStepExecutionUpdateUseCase.handle(new ProcessStepExecutionUpdateCommand(processId), settled.get());
        });
        return settled.get();
    }

    /**
     * Marks a fully rolled-back process COMPENSATED, and finishes it properly.
     *
     * <p>It was already ERROR while compensating (which blocks the normal flow and, for a child,
     * has already notified its parent as a failure); this records the clean-rollback terminal
     * state, which is sticky so nothing reverts it to ERROR.
     *
     * <p>Finishing it properly means the two things the normal completion path does and this one
     * did not, because the process stopped mid-flow rather than reaching an END:
     *
     * <ul>
     *   <li><b>The steps that never ran are cancelled.</b> They were left CREATED — indefinitely,
     *       on a process that is over — so the UI showed a finished saga still holding steps that
     *       looked like they were waiting for their turn.</li>
     *   <li><b>The completion percentage is 100.</b> The rollback ran to the end; the process is
     *       as finished as one that completed, and a bar frozen at 43% says the opposite.</li>
     * </ul>
     */
    private void markCompensated(Process process, List<StepExecution> executions) {
        if (ProcessStatus.COMPENSATED.equals(process.getStatus())) {
            return;
        }
        cancelStepsThatNeverRan(executions);
        var compensated = process.withStatus(ProcessStatus.COMPENSATED).withCompletionPercentage(100);
        if (compensated.getFinished() == null) {
            compensated = compensated.withFinished(EngineClock.now());
        }
        processRepository.save(compensated);
        notifyParentOfTheEnd(compensated);
    }

    /**
     * A child that rolled itself back — its flow reached an END with {@code compensate: true} — has a
     * parent PROCESS step still waiting on it, which hears now that it ended (and fails: the child did
     * not complete). For every other child this is a no-op: one that failed told its parent when it went
     * ERROR, and one the engine rolled back from outside has its parent step already CANCELLED.
     */
    private void notifyParentOfTheEnd(Process process) {
        if (process.getParentStepExecutionId() == null || notifyParentStepService == null) {
            return;
        }
        var notifier = notifyParentStepService.getIfAvailable();
        if (notifier != null) {
            notifier.processReachedTerminalStatus(process);
        }
    }

    /**
     * Records a halted saga rollback: a compensation step failed after its own retries, so the
     * process is <b>partially rolled back</b> and cannot finish undoing itself. Sets the distinct,
     * sticky {@link ProcessStatus#COMPENSATION_FAILED} terminal state — never leaving it in ERROR,
     * where a half-rolled-back saga would be indistinguishable from a plain failure and no metric
     * would fire.
     *
     * <p>Unlike {@link #markCompensated}, the completion percentage is left as it stands: the
     * rollback did NOT run to the end, and 100% would claim otherwise. The steps that never ran are
     * still cancelled — nothing can advance on a terminal process — and the failure is both metered
     * (the one compensation metric to alert on) and logged loudly. The parent of a child process
     * was already notified as a failure when this process first went ERROR, so no re-notification
     * is needed here.
     */
    private void markCompensationFailed(Process process, List<StepExecution> executions) {
        if (ProcessStatus.COMPENSATION_FAILED.equals(process.getStatus())) {
            return;
        }
        cancelStepsThatNeverRan(executions);
        var failed = process.withStatus(ProcessStatus.COMPENSATION_FAILED);
        if (failed.getFinished() == null) {
            failed = failed.withFinished(EngineClock.now());
        }
        processRepository.save(failed);
        notifyParentOfTheEnd(failed);
        workflowMetrics.compensationFailed(process.getWorkflowDefinitionId());
        log.warn("Saga rollback halted for process {} (definition {}): a compensation step failed after "
                        + "its retries, leaving the process partially rolled back. It is now "
                        + "COMPENSATION_FAILED and needs manual resolution.",
                process.getId(), process.getWorkflowDefinitionId());
    }

    /**
     * Cancels whatever is still live once the rollback is done — the same set an END transition
     * cancels when the flow reaches one. Nothing here can run any more: the frontier is held by a
     * failed step and the process is terminal.
     *
     * <p>"Still live" is not only rows waiting their turn. On a parallel flow, one branch failing
     * leaves its siblings dispatched and running at their workers, and flipping their row to
     * CANCELLED tells the worker nothing: it goes on and books a reservation for a saga that is
     * already rolled back — the very thing the rollback just finished undoing. So the in-flight
     * ones are cancelled the way {@code CancelProcessUseCase} has always cancelled them, with a
     * {@link TaskCancellationRequested}. The two paths do the same thing to a step and had no
     * business behaving differently.
     *
     * <p>The event is a request, not a guarantee: it races with the work, so a worker's handler
     * still has to be idempotent, and a worker that ignores the event is no worse off than before.
     * A step that timed out was already cancelled where the timeout was handled, and TIMEOUT is
     * terminal, so it never reaches this loop twice.
     */
    private void cancelStepsThatNeverRan(List<StepExecution> executions) {
        for (var execution : executions) {
            if (CANCELLABLE_AT_THE_END.contains(execution.getStatus())) {
                if (execution.getStatus().isInFlightAtAWorker()) {
                    downstreamEventPublisher.publish(execution.cancellation(),
                            execution.topic());
                }
                execution.updateStatus(StepExecutionStatus.CANCELLED);
                stepExecutionRepository.save(execution);
            }
        }
    }
}
