package io.mateu.workflow.application.usecases.stepexecution.update;

import io.mateu.workflow.application.services.DatabaseRefusals;
import io.mateu.workflow.application.services.EventFailures;
import io.mateu.workflow.application.services.RefusedWorkerReply;
import io.mateu.workflow.application.services.UnstoredAnswer;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.UnknownProcessException;
import io.mateu.workflow.application.out.UnknownStepExecutionException;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.services.AutoRetryService;
import io.mateu.workflow.application.services.MessageSubscriptionService;
import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.MessageType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class UpdateStepExecutionUseCase {

    private static final java.util.Set<StepExecutionStatus> TERMINAL_STATUSES = java.util.Set.of(
            StepExecutionStatus.COMPLETED,
            StepExecutionStatus.CANCELLED,
            StepExecutionStatus.ERROR,
            StepExecutionStatus.TIMEOUT);

    private static final java.util.Set<StepExecutionStatus> METERED_OUTCOMES = java.util.Set.of(
            StepExecutionStatus.COMPLETED,
            StepExecutionStatus.ERROR,
            StepExecutionStatus.TIMEOUT);

    final StepExecutionRepository repository;
    final LogMessageRepository logMessageRepository;
    final ProcessRepository processRepository;
    final ProcessLockService processLockService;
    final MessageSubscriptionService messageSubscriptionService;
    final WorkflowMetrics workflowMetrics;
    final AutoRetryService autoRetryService;

    /**
     * Optional (field-injected, so a hand-built use case keeps compiling): the AI usage ledger a reply's
     * {@code __usage} goes to. Without it the usage is still taken off the reply — it is never a process variable.
     */
    io.mateu.workflow.application.aiusage.AiUsageService aiUsageService;

    @Autowired(required = false)
    public void setAiUsageService(io.mateu.workflow.application.aiusage.AiUsageService aiUsageService) {
        this.aiUsageService = aiUsageService;
    }

    /**
     * Optional (field-injected): where the replies of detached tasks — tasks that belong to no process, such as a
     * polling trigger's {@code http-poll@1} — go instead of to a step execution.
     */
    io.mateu.workflow.application.detached.DetachedTaskReplies detachedTaskReplies;

    @Autowired(required = false)
    public void setDetachedTaskReplies(io.mateu.workflow.application.detached.DetachedTaskReplies detachedTaskReplies) {
        this.detachedTaskReplies = detachedTaskReplies;
    }

    /** Whether a worker's reply that does not say which attempt it is about is taken for the running one's. */
    public static final String ACCEPT_UNBOUND_REPLIES = "workflow.workers.accept-unbound-replies";

    boolean acceptUnboundReplies;

    @org.springframework.beans.factory.annotation.Value("${" + ACCEPT_UNBOUND_REPLIES + ":false}")
    public void setAcceptUnboundReplies(boolean acceptUnboundReplies) {
        this.acceptUnboundReplies = acceptUnboundReplies;
    }

    /** An update the engine itself, or code running in its own process, reports. */
    public void handle(UpdateStepExecutionCommand command) {
        handle(command, null, false);
    }

    /**
     * A reply that came in from a worker, over any channel. It has to be about the dispatch the step is on:
     * besides the attempt it names, which every update is held to, it must not name another process than the
     * step's, and — once the step was dispatched more than once — it must name its attempt, for without it the
     * late reply of an abandoned dispatch reads the same as the running one's.
     *
     * @param processId the process the reply names; null when it names none
     */
    public void handleReply(UpdateStepExecutionCommand command, String processId) {
        handle(command, processId, true);
    }

    /** Absent in hand-built instances (tests). */
    @Autowired(required = false)
    io.mateu.workflow.application.services.StepTooLargeService stepTooLarge;

    private void handle(UpdateStepExecutionCommand command, String reportedProcessId, boolean reply) {
        try {
            store(command, reportedProcessId, reply);
            UnstoredAnswer.stored(command);
        } catch (RuntimeException e) {
            if (EventFailures.isRetryable(e)) {
                UnstoredAnswer.notStored(command);
                throw e;
            }
            if (!DatabaseRefusals.statementTooLarge(e) || command.variables() == null || command.variables().isEmpty()
                    || TransactionSynchronizationManager.isActualTransactionActive()) {
                throw e; // inside a caller's transaction, which is lost: the caller's to answer (OrchestratorKafkaConsumerConfig)
            }
            log.error("The answer for step execution {} cannot be stored; failing the step", command.stepId(), e);
            store(new UpdateStepExecutionCommand(command.stepId(), java.util.List.of(),
                    RefusedWorkerReply.reasonOf(TOO_LARGE_TO_STORE), StepExecutionStatus.ERROR, true, command.attempt(),
                    command.invocationId(), false, command.stateSequence(), command.workerId(), command.actor()),
                    reportedProcessId, reply);
        }
    }

    /** Why an answer the database has no room for in one statement fails its step. */
    public static final String TOO_LARGE_TO_STORE = "with it, the process's variables no longer fit in one statement of"
            + " the database: raise max_allowed_packet, or return a reference instead of the document";

    private void store(UpdateStepExecutionCommand command, String reportedProcessId, boolean reply) {
        if (io.mateu.workflow.application.detached.DetachedTasks.isDetached(command.stepId())) {
            // Not a step's: no process to lock, no step execution to update.
            if (detachedTaskReplies != null) {
                detachedTaskReplies.route(command);
            } else {
                log.warn("Dropping a reply for detached task {}: nothing routes detached replies here", command.stepId());
            }
            return;
        }
        var processId = repository.findById(command.stepId())
                .orElseThrow(() -> new UnknownStepExecutionException(command.stepId()))
                .getProcessId();
        if (reportedProcessId != null && !reportedProcessId.equals(processId)) {
            log.warn("Ignoring status update {} for step execution {}: it names process {}, and the step is of {}",
                    command.status(), command.stepId(), reportedProcessId, processId);
            return;
        }

        // Waiting rather than dropping: silently discarding a worker status update because
        // another node happened to hold the process would leave the step PENDING/RUNNING
        // forever. The wait is the database's row-lock queue now, not a sleep loop.
        // The lock queue should block until this attempt owns the process; if it still comes
        // back unacquired (a lost race / rebalance) the worker's result must not be dropped —
        // that would leave the step PENDING/RUNNING forever. It fails with a retryable exception
        // so whoever delivered the event redelivers it, exactly as for a lost concurrent write.
        try {
            ProcessLockService.runExclusivelyOrThrow(processLockService, processId, () -> doUpdate(command, reply));
        } catch (io.mateu.workflow.application.out.TooLargeToStoreException e) {
            // Reported again, it would be refused again: with what this step returned the process does not fit.
            if (stepTooLarge == null || !stepTooLarge.failed(command.stepId(), e)) {
                throw e;
            }
        }
    }

    /**
     * A COMPLETED report for a run the engine had cancelled after starting it, of a step that declares
     * a compensation: work that happened and must be undone, not a stale answer. Two runs qualify:
     *
     * <ul>
     *   <li>a <b>forEach iteration</b> — its forEach failed fast, or stopped because the process
     *       failed, while the iteration's work was under way;</li>
     *   <li>an <b>ordinary step</b> the flow cancelled while it ran: a sibling branch failed and the
     *       rollback, once done, cancelled what was still in flight; another branch reached END; or
     *       an XOR join with {@code compensateLosers} went on with another branch.</li>
     * </ul>
     *
     * <p>Neither when an operator cancelled the process: a cancellation is not a rollback, it compensates nothing.
     *
     * <p>The run is kept as a completed one; the saga's rollback (a failed process) or the cleanup of
     * abandoned branches (one that did not fail) then compensates it. Only the attempt that was
     * running when it was cancelled counts, and a run something has since replaced (superseded — a
     * retry of the forEach, a loop going round, a retry from an earlier step, a restart, a migration)
     * is left out: its work runs again under the new execution.
     */
    static boolean isLateCompletionOfACancelledRun(io.mateu.workflow.domain.aggregates.StepExecution execution,
                                                   UpdateStepExecutionCommand command,
                                                   io.mateu.workflow.domain.aggregates.ProcessStatus processStatus) {
        if (command.status() != StepExecutionStatus.COMPLETED
                || execution.getStatus() != StepExecutionStatus.CANCELLED
                || execution.isSuperseded()
                || execution.getStartedAt() == null
                || execution.getInvocationId() != null
                || (command.attempt() != null && command.attempt() != execution.getDispatchCount())) {
            return false;
        }
        if (processStatus == io.mateu.workflow.domain.aggregates.ProcessStatus.CANCELLED
                || !execution.isIteration() && (execution.isContainer() || processStatus == null)) {
            return false;
        }
        try {
            var step = io.mateu.core.infra.JsonSerializer.pojoFromJson(execution.getStepJson(),
                    io.mateu.workflow.domain.aggregates.Step.class);
            return step.compensable() && step.compensationStepId() != null && !step.compensationStepId().isBlank();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether this COMPLETED is the work of a compensable step whose timeout failed the process: the unit
     * exists and only a rollback can undo it. Not a timeout the step or its
     * group routes — the flow went on from that one, down a path that says what to do about it — nor one of a
     * process an operator cancelled, or that has been picked up again since.
     */
    static boolean isLateCompletionOfATimedOutRun(StepExecution execution, UpdateStepExecutionCommand command,
                                                  io.mateu.workflow.domain.aggregates.ProcessStatus processStatus) {
        if (command.status() != StepExecutionStatus.COMPLETED
                || execution.getStatus() != StepExecutionStatus.TIMEOUT
                || execution.isSuperseded() || execution.isContainer() || execution.isIteration()
                || execution.getStartedAt() == null || execution.getInvocationId() != null
                || (command.attempt() != null && command.attempt() != execution.getDispatchCount())
                || processStatus == null) {
            return false;
        }
        switch (processStatus) {
            case RUNNING, ERROR, COMPENSATED, COMPENSATION_FAILED -> { }
            default -> {
                return false;
            }
        }
        try {
            var step = io.mateu.core.infra.JsonSerializer.pojoFromJson(execution.getStepJson(),
                    io.mateu.workflow.domain.aggregates.Step.class);
            return step.compensable() && step.compensationStepId() != null && !step.compensationStepId().isBlank()
                    && io.mateu.workflow.domain.services.StepGroups.isFinalFailure(execution, step)
                    && !io.mateu.workflow.domain.services.StepGroups.handledByGroup(execution, step);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether {@code reported} is a status a task's outcome can be reported in: running, completed, failed or
     * timed out — and, for an agent's invocation only, waiting for a review or cancelled.
     */
    static boolean isReportable(StepExecutionStatus reported, io.mateu.workflow.domain.aggregates.StepExecution execution) {
        if (reported == null) {
            return false;
        }
        return switch (reported) {
            case RUNNING, COMPLETED, ERROR, TIMEOUT -> true;
            case REVIEW_REQUIRED, CANCELLED -> execution.getInvocationId() != null;
            case CREATED, PENDING, AWAITING_RETRY, WAITING_ON_LOCK -> false;
        };
    }

    private io.mateu.workflow.domain.aggregates.ProcessStatus processStatusOf(
            io.mateu.workflow.domain.aggregates.StepExecution execution) {
        return processRepository.findById(execution.getProcessId())
                .map(io.mateu.workflow.domain.aggregates.Process::getStatus)
                .orElse(null);
    }

    /**
     * Whether a reply without an attempt could be a late one: the step was dispatched before. A USER_TASK's is
     * taken: each dispatch opens a task of its own and closes the previous one, and a task opened by an engine
     * older than 2.55 does not know its attempt — refusing it would leave nobody able to answer the step.
     */
    private boolean cannotTellItsAttempt(UpdateStepExecutionCommand command, StepExecution execution) {
        if (acceptUnboundReplies || command.attempt() != null || execution.getInvocationId() != null
                || execution.getDispatchCount() <= 1) {
            return false;
        }
        try {
            return !io.mateu.workflow.domain.aggregates.StepType.USER_TASK.equals(io.mateu.core.infra.JsonSerializer
                    .pojoFromJson(execution.getStepJson(), io.mateu.workflow.domain.aggregates.Step.class).type());
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Whether {@code command} is the forms engine's answer ({@link
     * io.mateu.workflow.dtos.events.integration.TaskStatusChanged#FORMS_ENGINE}) to a step that is not a USER_TASK: a
     * person's answer through a form is never taken for any other step, whatever the task's record named.
     */
    static boolean isFormsAnswerForAnotherKindOfStep(UpdateStepExecutionCommand command, StepExecution execution) {
        if (!io.mateu.workflow.dtos.events.integration.TaskStatusChanged.FORMS_ENGINE.equals(command.workerId())) {
            return false;
        }
        try {
            return !io.mateu.workflow.domain.aggregates.StepType.USER_TASK.equals(io.mateu.core.infra.JsonSerializer
                    .pojoFromJson(execution.getStepJson(), io.mateu.workflow.domain.aggregates.Step.class).type());
        } catch (RuntimeException e) {
            return true;
        }
    }

    private void doUpdate(UpdateStepExecutionCommand command, boolean reply) {
        var stepExecutionId = command.stepId();
        var execution = repository.findById(command.stepId())
                .orElseThrow(() -> new UnknownStepExecutionException(stepExecutionId));
        if (execution.getInvocationId() != null
                && !java.util.Objects.equals(execution.getInvocationId(), command.invocationId())) {
            log.warn("Ignoring stale or uncorrelated agent update for {}", execution.id());
            return;
        }
        if (isFormsAnswerForAnotherKindOfStep(command, execution)) {
            log.warn("Ignoring an answer from the forms engine for step execution {} of process {}: it is not a"
                    + " USER_TASK, and the forms engine answers only those", execution.id(), execution.getProcessId());
            return;
        }
        // Model usage the reply reports (__usage) is accounted for and taken off the reply here, before any of
        // the checks below may drop it: a late or stale answer still spent what it spent, and it must never
        // reach the process as a variable (nor count against an agent's "exactly its outputVariable").
        var usage = io.mateu.workflow.application.aiusage.AiUsageService.split(command.variables());
        if (!usage.usage().isEmpty()) {
            if (aiUsageService != null) {
                aiUsageService.record(execution,
                        command.attempt() != null ? command.attempt() : execution.getDispatchCount(),
                        command.status() == null ? null : command.status().name(), usage.usage());
            }
            command = new UpdateStepExecutionCommand(command.stepId(), usage.variables(), command.log(),
                    command.status(), command.nonRetryable(), command.attempt(), command.invocationId(),
                    command.reviewResolved(), command.stateSequence(), command.workerId(), command.actor());
        }
        if (command.status() == StepExecutionStatus.REVIEW_REQUIRED && execution.getInvocationId() == null) return;
        if (execution.getInvocationId() != null && command.stateSequence() != null
                && execution.getLastAgentStateSequence() != null
                && command.stateSequence() <= execution.getLastAgentStateSequence()) return;
        if (execution.getStatus() == StepExecutionStatus.REVIEW_REQUIRED && command.status() == StepExecutionStatus.RUNNING
                && (!command.reviewResolved() || execution.getAgentHoldReason() != null)) return;
        if (execution.getStatus() == StepExecutionStatus.REVIEW_REQUIRED && command.status() == StepExecutionStatus.CANCELLED
                && "TIMEOUT".equals(execution.getAgentHoldReason())) {
            command = new UpdateStepExecutionCommand(command.stepId(), java.util.List.of(), command.log(),
                    StepExecutionStatus.TIMEOUT, true, command.attempt(), command.invocationId(), true, command.stateSequence());
        }
        if (execution.getStatus() == StepExecutionStatus.CANCELLED
                && command.status() == StepExecutionStatus.COMPLETED
                && isLateCompletionOfACancelledRun(execution, command, processStatusOf(execution))) {
            // The engine cancelled this run (its forEach failed fast; the rollback, once done, cancelled
            // what was still in flight; another branch reached END; an XOR join abandoned its branch)
            // while the work was already under way, and the work won the race. The unit exists in the system it was done in:
            // dropping this report — as for any late answer below — would leave it there with nobody
            // to undo it. Keep it as a completed run instead; the saga's rollback picks it up (see
            // CompensationService).
            var lateProcess = processRepository.findById(execution.getProcessId()).orElse(null);
            var lateMapping = lateProcess == null ? new MappedOutput(command.variables(), null)
                    : mappedOutput(execution, command.variables(), lateProcess);
            execution.completeAfterCancellation(lateMapping.failure() == null ? lateMapping.variables() : command.variables());
            repository.save(execution);
            return;
        }
        if (isLateCompletionOfATimedOutRun(execution, command, processStatusOf(execution))) {
            // The same race against the step's own time limit, in a process that timeout failed: the work was
            // done after all, and the process has failed without it. Kept, and the process asked to roll back —
            // the timeout that failed it is gone from its steps, and the rollback must not depend on it.
            var failedProcess = processRepository.findById(execution.getProcessId()).orElseThrow();
            var mapping = mappedOutput(execution, command.variables(), failedProcess);
            if (!failedProcess.isRollbackRequested()) {
                failedProcess = failedProcess.withRollbackReason("step '" + execution.getStepId()
                        + "' completed after it had timed out");
                processRepository.save(failedProcess.getStatus() == io.mateu.workflow.domain.aggregates.ProcessStatus.RUNNING
                        ? failedProcess.withStatus(io.mateu.workflow.domain.aggregates.ProcessStatus.ERROR) : failedProcess);
            }
            execution.completeAfterCancellation(mapping.failure() == null ? mapping.variables() : command.variables());
            repository.save(execution);
            return;
        }
        if (TERMINAL_STATUSES.contains(execution.getStatus())) {
            // Late report from a worker whose task already reached a final state
            // (timed out, cancelled, …) — applying it would resurrect the step.
            log.warn("Ignoring status update {} for step execution {} already in terminal status {}",
                    command.status(), execution.id(), execution.getStatus());
            return;
        }
        if (StepExecutionStatus.AWAITING_RETRY.equals(execution.getStatus()) && !isItsChildCompleting(execution, command)) {
            // Parked waiting out its backoff: no attempt is running, so whatever this reports is
            // about the attempt that already failed — typically the same failure redelivered.
            // Applying it again would park the step a second time and burn another attempt.
            log.warn("Ignoring status update {} for step execution {} awaiting its retry",
                    command.status(), execution.id());
            return;
        }
        if (command.attempt() != null && command.attempt() != execution.getDispatchCount()) {
            // A reply about an attempt that is no longer the step's: the process was restarted, or
            // the step timed out and was dispatched again, under the same step execution id. The
            // abandoned attempt's worker may still answer — applying it would hand the running
            // attempt a result it never produced (or complete a step that has not even started).
            log.warn("Ignoring status update {} for step execution {} from attempt {} — the current one is {}",
                    command.status(), execution.id(), command.attempt(), execution.getDispatchCount());
            return;
        }
        if (reply && cannotTellItsAttempt(command, execution)) {
            log.warn("Ignoring status update {} for step execution {}: it does not say which attempt it is about, and"
                            + " the step is on attempt {}. The worker has to echo TaskExecutionRequested.attempt"
                            + " (WorkerReply does); {}=true takes such replies meanwhile",
                    command.status(), execution.id(), execution.getDispatchCount(), ACCEPT_UNBOUND_REPLIES);
            return;
        }
        if (!isReportable(command.status(), execution)) {
            // A report says what became of a task: that it runs, that it finished, that it failed. The other
            // statuses are the engine's own bookkeeping, and applied as reported they were instructions —
            // CREATED had the step dispatched again on every report, and CANCELLED, from an ordinary worker,
            // ended the step with nothing after it, so the process completed around it.
            log.warn("Ignoring status update {} for step execution {}: not a status a task is reported in",
                    command.status(), execution.id());
            return;
        }
        if (StepExecutionStatus.CREATED.equals(execution.getStatus())) {
            // Not dispatched yet (its turn has not come, or it went back to wait for a retry's dispatch):
            // there is no task this could be the outcome of, and taking it would run the flow on from a
            // step that never ran.
            log.warn("Ignoring status update {} for step execution {}, which has not been dispatched",
                    command.status(), execution.id());
            return;
        }
        // Checked after the attempt: a retried HTTP_CALL that re-armed its wait ignores the previous
        // attempt's report above, so only the current attempt's response can be recorded below.
        var awaitsReply = awaitsReply(execution);
        if (awaitsReply && StepExecutionStatus.RUNNING.equals(command.status())) {
            // An HTTP_CALL waiting for a reply stays PENDING while its worker runs: PENDING is what a
            // reply correlates against, and the step's timeout bounds the whole exchange.
            log.debug("Step execution {} awaits a reply; its worker's RUNNING report leaves it PENDING", execution.id());
            return;
        }
        var executionProcessId = execution.getProcessId();
        var process = processRepository.findById(executionProcessId)
                .orElseThrow(() -> new UnknownProcessException(executionProcessId));
        // Only a successful agent result may cross the process-variable boundary.
        var resultVariables = command.variables();
        if (execution.getInvocationId() != null) {
            if (command.status() == StepExecutionStatus.COMPLETED) {
                var step = io.mateu.core.infra.JsonSerializer.pojoFromJson(execution.getStepJson(), io.mateu.workflow.domain.aggregates.Step.class);
                if (resultVariables == null || resultVariables.size() != 1
                        || !step.agent().outputVariable().equals(resultVariables.getFirst().name())) {
                    throw new IllegalArgumentException("Agent completion must contain exactly its declared outputVariable");
                }
                // Validate JSON syntax again at the engine boundary. The runtime validates its schema.
                new io.mateu.workflow.expression.JsonFunctions().parse(resultVariables.getFirst().value());
            } else resultVariables = java.util.List.of();
        }
        if (command.status() == StepExecutionStatus.RUNNING && resultVariables != null && !resultVariables.isEmpty()) {
            // Variables a task reports while it runs (TaskContext.variables, the worker API's /variables — 2.50).
            var names = resultVariables.stream().map(io.mateu.workflow.domain.aggregates.Variable::name).toList();
            if (declaresOutputMapping(execution)) {
                // Its mapping is the contract: what reaches the process is that and nothing else, computed from
                // the completion. A partial, unmapped write mid-task would break it, so it is not applied.
                logMessageRepository.save(new LogMessage(UUID.randomUUID().toString(), EngineClock.now(),
                        execution.getProcessId(), execution.id(), MessageType.Warning.name(),
                        "Variables " + names + " reported while the task runs were not applied: step "
                                + execution.getStepId() + " declares an output mapping, so only its mapped outputs "
                                + "reach the process when it completes", "system"));
                resultVariables = java.util.List.of();
            } else if (command.log() == null || command.log().isBlank()) {
                command = new UpdateStepExecutionCommand(command.stepId(), command.variables(),
                        "Task reported variables " + names + " while running", command.status(), command.nonRetryable(),
                        command.attempt(), command.invocationId(), command.reviewResolved(), command.stateSequence(),
                        command.workerId(), command.actor());
            }
        }
        if (command.status() == StepExecutionStatus.COMPLETED) {
            // The step's output mapping: what reaches the process — that and nothing else — computed from
            // what it returned. One that cannot be evaluated fails the step for good: the same reply would
            // fail it the same way on every retry.
            var mapping = mappedOutput(execution, resultVariables, process);
            if (mapping.failure() != null) {
                resultVariables = java.util.List.of();
                command = new UpdateStepExecutionCommand(command.stepId(), java.util.List.of(),
                        "The step's output could not be mapped: " + mapping.failure(), StepExecutionStatus.ERROR, true,
                        command.attempt(), command.invocationId(), command.reviewResolved(), command.stateSequence());
            } else {
                resultVariables = mapping.variables();
            }
        }
        boolean processChanged = !execution.isIteration();
        if (execution.isIteration()) {
            // A forEach iteration never writes the process: parallel iterations would race on the same
            // variables. What it reports stays on it, for its container's output to collect.
            execution.recordOutput(resultVariables);
        } else if (resultVariables != null && !resultVariables.isEmpty()
                && io.mateu.workflow.domain.services.AbandonedBranchService.isOnALosingBranch(execution.getStepId(),
                        repository.findByProcessId(execution.getProcessId()))) {
            // Its branch already lost an XOR join with compensateLosers — another branch reached the
            // join first. What it reports is not the outcome the flow goes on with, so it must not
            // overwrite the winner's variables: it stays on this run, where its compensation reads it.
            execution.recordOutput(resultVariables);
            execution.logInfo("Step " + execution.getStepId() + " reported after its branch lost an XOR join "
                    + "(compensateLosers): its variables are kept on this run, not written to the process.");
        } else {
            process.updateVariables(resultVariables);
            execution.keepOutputForCompensation(resultVariables);
        }

        if (command.status() == StepExecutionStatus.REVIEW_REQUIRED) {
            processChanged = true;
            process = process.withStatus(io.mateu.workflow.domain.aggregates.ProcessStatus.PAUSED)
                    .withPausedAt(io.mateu.workflow.time.EngineClock.now());
        }
        if (execution.getStatus() == StepExecutionStatus.REVIEW_REQUIRED
                && command.status() != StepExecutionStatus.REVIEW_REQUIRED) {
            processChanged = true;
            var executionId = execution.id();
            boolean anotherReview = repository.findByProcessId(execution.getProcessId()).stream()
                    .anyMatch(other -> !other.id().equals(executionId) && other.getStatus() == StepExecutionStatus.REVIEW_REQUIRED);
            if (!anotherReview) process = process.withStatus(command.status() == StepExecutionStatus.CANCELLED
                    && "CANCELLED".equals(execution.getAgentHoldReason())
                    ? io.mateu.workflow.domain.aggregates.ProcessStatus.CANCELLED
                    : io.mateu.workflow.domain.aggregates.ProcessStatus.RUNNING).withPausedAt(null);
            if (command.status() == StepExecutionStatus.RUNNING) {
                // Reconciliation renewed the worker's execution budget. Human waiting consumes none.
                execution = execution.withStartedAt(io.mateu.workflow.time.EngineClock.now());
            }
            execution = execution.withAgentHoldReason(null);
        }
        if (processChanged) processRepository.save(process);

        if (awaitsReply && StepExecutionStatus.COMPLETED.equals(command.status())) {
            // The request was answered (2xx, response mapped into the process above), but the step is
            // complete only when its reply is correlated. It keeps waiting — armed since it started —
            // under the same timeout; a reply that came first already completed it (terminal, above).
            messageSubscriptionService.rearm(process);
            logMessageRepository.save(new LogMessage(UUID.randomUUID().toString(), EngineClock.now(),
                    execution.getProcessId(), execution.id(), MessageType.Info.name(),
                    "Request answered; waiting for reply '" + execution.getAwaitingMessageName() + "'", "system"));
            return;
        }

        if (execution.getInvocationId() != null && command.stateSequence() != null)
            execution = execution.withLastAgentStateSequence(command.stateSequence());

        // A worker that says its failure is final (FailureMarkers) spares the step its retries.
        var nonRetryable = (StepExecutionStatus.ERROR.equals(command.status()) || StepExecutionStatus.TIMEOUT.equals(command.status()))
                && (command.nonRetryable() || io.mateu.workflow.worker.FailureMarkers.isNonRetryable(command.log()));
        if (StepExecutionStatus.RUNNING.equals(command.status())) {
            // Who holds the task now (an HTTP worker's activation names it; a redelivery replaces it).
            execution.assignWorker(command.workerId());
        }
        execution.recordActor(command.actor());
        execution.updateStatus(command.status(), nonRetryable);
        // A failure with retries left is parked for its retry here, in the same transaction that
        // records it, so no reader ever sees it as a final ERROR in between (see AutoRetryService).
        boolean reviewHoldsRetry = (execution.getStatus() == StepExecutionStatus.ERROR
                || execution.getStatus() == StepExecutionStatus.TIMEOUT)
                && repository.findByProcessId(execution.getProcessId()).stream()
                        .anyMatch(step -> step.getStatus() == StepExecutionStatus.REVIEW_REQUIRED);
        if (!reviewHoldsRetry) autoRetryService.parkForRetryIfAttemptsLeft(execution, nonRetryable);
        repository.save(execution);

        // The variables just written may be the ones a sibling WAIT_FOR_MESSAGE correlates
        // on, and its stored key has to follow them.
        messageSubscriptionService.rearm(process);

        // The terminal-status guard above makes this idempotent under redelivery.
        if (METERED_OUTCOMES.contains(command.status())) {
            var duration = execution.getStartedAt() != null
                    ? Duration.between(execution.getStartedAt(), EngineClock.now()) : null;
            workflowMetrics.stepExecutionFinished(execution.getWorkflowDefinitionId(), command.status(), duration);
        }

        recordWhatHappened(command, execution);
    }

    /**
     * A PROCESS step waiting out its backoff, told that its child COMPLETED. Unlike a worker's attempt,
     * the child outlives the step's timeout — the retry re-attaches to it — so its completion during the
     * backoff is the step's outcome, not a stale report about the attempt that timed out.
     */
    private static boolean isItsChildCompleting(StepExecution execution, UpdateStepExecutionCommand command) {
        if (command.status() != StepExecutionStatus.COMPLETED || command.attempt() != null) {
            return false;
        }
        try {
            return io.mateu.workflow.domain.aggregates.StepType.PROCESS.equals(io.mateu.core.infra.JsonSerializer
                    .pojoFromJson(execution.getStepJson(), io.mateu.workflow.domain.aggregates.Step.class).type());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** What an output mapping made of a reply: the variables to write, or why it could not. */
    record MappedOutput(java.util.List<io.mateu.workflow.domain.aggregates.Variable> variables, String failure) {
    }

    /**
     * {@code returned} through the step's {@code output} mapping (ACTION, USER_TASK, RULE, PROCESS); unchanged
     * for a step that maps none.
     */
    static MappedOutput mappedOutput(StepExecution execution,
                                     java.util.List<io.mateu.workflow.domain.aggregates.Variable> returned,
                                     io.mateu.workflow.domain.aggregates.Process process) {
        io.mateu.workflow.domain.aggregates.Step step;
        try {
            step = io.mateu.core.infra.JsonSerializer.pojoFromJson(execution.getStepJson(),
                    io.mateu.workflow.domain.aggregates.Step.class);
        } catch (RuntimeException e) {
            return new MappedOutput(returned, null);
        }
        if (step == null || step.output() == null || step.type() == null
                || !io.mateu.workflow.analysis.IoMappingRules.MAPPED_TYPES.contains(step.type().name())) {
            return new MappedOutput(returned, null);
        }
        try {
            return new MappedOutput(io.mateu.workflow.domain.services.StepIoMapping.output(step, returned, process,
                    execution.id()), null);
        } catch (io.mateu.workflow.domain.services.StepIoMapping.MappingException e) {
            return new MappedOutput(java.util.List.of(), e.getMessage());
        }
    }

    /** Whether the step maps its outputs ({@code output:} on a step type that has one), as {@link #mappedOutput} applies it. */
    static boolean declaresOutputMapping(StepExecution execution) {
        try {
            var step = io.mateu.core.infra.JsonSerializer.pojoFromJson(execution.getStepJson(),
                    io.mateu.workflow.domain.aggregates.Step.class);
            return step != null && step.output() != null && step.type() != null
                    && io.mateu.workflow.analysis.IoMappingRules.MAPPED_TYPES.contains(step.type().name());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Whether this is an HTTP_CALL (or PUBLISH_EVENT) whose completion is its reply, not its worker's report. */
    private static boolean awaitsReply(StepExecution execution) {
        try {
            return io.mateu.core.infra.JsonSerializer.pojoFromJson(execution.getStepJson(),
                    io.mateu.workflow.domain.aggregates.Step.class).awaitsReply();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Writes the step's own account of the transition into the process log.
     *
     * <p>{@link UpdateStepExecutionCommand#log()} is what the caller had to say about it — a
     * worker's message, or the exception the engine caught on its behalf when one escaped. It was
     * accepted by the command and then dropped here, every time: the log recorded "Task status
     * changed to ERROR" and nothing about why, so a process that failed carried no trace of the
     * failure and an operator had to go and find the application's stdout.
     *
     * <p>Typed by outcome rather than by who wrote it, so a failure lands where failures are read
     * — the Errors tab, and the graph's hover card — and everything else stays out of it.
     */
    private void recordWhatHappened(UpdateStepExecutionCommand command, StepExecution execution) {
        var reported = command.log() == null ? "" : command.log().trim();
        var failed = StepExecutionStatus.ERROR.equals(command.status())
                || StepExecutionStatus.TIMEOUT.equals(command.status());
        logMessageRepository.save(new LogMessage(
                UUID.randomUUID().toString(),
                EngineClock.now(),
                execution.getProcessId(),
                execution.id(),
                (failed ? MessageType.Error : MessageType.Info).name(),
                // A failure with nothing said about it still gets a line, so the Errors tab shows
                // that it happened rather than nothing at all.
                reported.isEmpty() ? "Task status changed to " + command.status().name() : reported,
                "system"
        ));
    }
}
