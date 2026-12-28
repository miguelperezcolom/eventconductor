package io.mateu.workflow.application.usecases.process.operate;

import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.services.CompensationService;
import io.mateu.workflow.domain.services.StepExecutions;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

/**
 * When an operator may change a live process by hand, decided once and asked twice: by the door that
 * takes the request (the REST API answers {@code 409} with the reason, the UI and MCP say it) and by
 * the use case that carries it out on the node that owns the process, under its lock — where the
 * process may have moved on since the door looked. Each {@code whyNot…} answers null when the
 * operation is allowed, or the reason it is not.
 *
 * <h2>The common rules</h2>
 *
 * <ul>
 *   <li>Only a <b>live</b> process is operated on: RUNNING, PAUSED or ERROR. PENDING has not started;
 *       COMPLETED, CANCELLED, COMPENSATED and COMPENSATION_FAILED are finished (a cancelled process is
 *       picked up again with retry or restart, which revive what the cancel stopped).</li>
 *   <li>A failed process whose <b>saga rollback is under way</b> — a compensation is about to run or is
 *       running — is not touched: the rollback is undoing what a manual completion or a re-run would
 *       build on. Once it ends the process is COMPENSATED or COMPENSATION_FAILED, finished either way.
 *       Setting variables is the exception, and is allowed: it moves no step.</li>
 * </ul>
 *
 * <h2>AGENT invocations</h2>
 *
 * <p>An AGENT step's invocation has effects outside the engine (its runtime, a model, the tools it calls),
 * and its outcome is known only when its runtime says so, correlated by the invocation id. So:
 *
 * <ul>
 *   <li>While any AGENT invocation of the process is <b>under review</b> (REVIEW_REQUIRED, the process
 *       PAUSED), no operation that moves a step is carried out — completing a step by hand, retrying from a
 *       step, migrating: only the runtime's correlated reconciliation releases the hold. Setting variables is
 *       allowed (it moves no step, and the agent's request was rendered and pinned before dispatch).</li>
 *   <li>An AGENT invocation <b>in flight</b> (PENDING, RUNNING) is not completed, reset or re-dispatched by
 *       hand: its outcome would be unknown, and a second invocation would run beside it. Cancelling the
 *       process is the way to stop it — the cancellation waits for the runtime to confirm.</li>
 * </ul>
 *
 * <h2>Loops and forEach</h2>
 *
 * <p>The operations reason over the process's <b>current</b> executions, as the orchestrator does
 * ({@link StepExecutions#current}): a loop's earlier passes are history (superseded) and are never
 * operated on; a forEach is one step, its container, whose iterations it drives. An iteration can be
 * completed by hand while its container is still running it; a whole forEach is completed, or run
 * again from, through its container.
 */
@Component
@RequiredArgsConstructor
public class ProcessOperationRules {

    /** The statuses a process is operated on in. */
    public static final Set<ProcessStatus> LIVE = EnumSet.of(
            ProcessStatus.RUNNING, ProcessStatus.PAUSED, ProcessStatus.ERROR);

    /** The statuses of a step that can be completed by hand: started and not finished, or failed. */
    public static final Set<StepExecutionStatus> COMPLETABLE = EnumSet.of(
            StepExecutionStatus.PENDING, StepExecutionStatus.RUNNING, StepExecutionStatus.AWAITING_RETRY,
            StepExecutionStatus.ERROR, StepExecutionStatus.TIMEOUT);

    final CompensationService compensationService;

    // ── Set variables ────────────────────────────────────────────────────────────────────────────

    public String whyNotSetVariables(Process process) {
        return live(process);
    }

    // ── Complete a step ──────────────────────────────────────────────────────────────────────────

    /**
     * @param target the step execution to complete — already known to belong to the process
     */
    public String whyNotCompleteStep(Process process, StepExecution target, List<StepExecution> steps) {
        var notLive = live(process);
        if (notLive != null) {
            return notLive;
        }
        var review = agentUnderReview(steps);
        if (review != null) {
            return review;
        }
        // The step itself, or — for a forEach container — any of its iterations.
        var inFlight = agentInFlight(steps.stream().filter(se -> se.getId().equals(target.getId())
                || target.getId().equals(se.getParentExecutionId())).toList());
        if (inFlight != null) {
            return inFlight;
        }
        if (rollbackUnderway(process, steps)) {
            return "its saga rollback is under way";
        }
        if (target.isSuperseded()) {
            return "this execution is history: a later pass of the loop replaced it";
        }
        if (StepExecutionStatus.COMPLETED.equals(target.getStatus())) {
            return "the step is already COMPLETED";
        }
        if (alreadyHandled(target)) {
            // Completing it would open its normal path beside the route the flow is already on.
            return "the flow already went on from this failure, down the route that handles it"
                    + " (the step's onTimeout, or its group's onError/onTimeout)";
        }
        if (target.isIteration()) {
            var container = steps.stream().filter(se -> se.getId().equals(target.getParentExecutionId()))
                    .findFirst().orElse(null);
            if (container == null || !StepExecutionStatus.PENDING.equals(container.getStatus())) {
                return "its forEach step is " + (container == null ? "gone" : container.getStatus())
                        + "; complete or retry the forEach step itself";
            }
        }
        if (!COMPLETABLE.contains(target.getStatus())) {
            return "the step is " + target.getStatus() + "; only a PENDING, RUNNING, AWAITING_RETRY, ERROR or"
                    + " TIMEOUT step is completed by hand";
        }
        var step = stepOf(target);
        if (step != null && (StepType.LOCK.equals(step.type()) || StepType.UNLOCK.equals(step.type()))) {
            // Completing a LOCK without taking the lock would let the process into a critical section
            // it does not own; an UNLOCK without releasing would keep the lock. The engine resolves
            // both on its own — there is nothing for a hand to do.
            return "a " + step.type() + " step is resolved by the engine, not by hand";
        }
        if (isCompensation(target, steps)) {
            return "the step is a compensation, which only the saga rollback runs";
        }
        return null;
    }

    /** Whether completing {@code target} by hand gets a failed process going again: no other failure holds it. */
    public static boolean reopensTheProcess(Process process, StepExecution target, List<StepExecution> steps) {
        return ProcessStatus.ERROR.equals(process.getStatus()) && !target.isIteration() && StepExecutions.current(steps).stream()
                .noneMatch(se -> !se.getId().equals(target.getId()) && holdsTheFlow(se));
    }

    // ── Retry from a step ────────────────────────────────────────────────────────────────────────

    /** What a retry from a step resets: the step ids, and their executions. */
    public record RetryPlan(Set<String> stepIds, List<StepExecution> executions) {
    }

    /**
     * The steps a retry from {@code stepId} reopens — that step and everything downstream of it — or
     * the reason it cannot be done (thrown as {@link Refused}).
     */
    public RetryPlan planRetryFrom(Process process, String stepId, List<StepExecution> allSteps) {
        var notLive = live(process);
        if (notLive != null) {
            throw new Refused(notLive);
        }
        // The current view: a loop's earlier passes are history, and a forEach is its container.
        var steps = StepExecutions.current(allSteps);
        var targets = steps.stream().filter(se -> stepId.equals(se.getStepId())).toList();
        if (targets.isEmpty()) {
            throw new Refused("the process has no step '" + stepId + "'");
        }
        if (rollbackUnderway(process, allSteps)) {
            throw new Refused("its saga rollback is under way");
        }
        var review = agentUnderReview(allSteps);
        if (review != null) {
            throw new Refused(review);
        }
        if (targets.stream().anyMatch(target -> isCompensation(target, steps))) {
            throw new Refused("step '" + stepId + "' is a compensation, which only the saga rollback runs");
        }
        if (targets.stream().noneMatch(ProcessOperationRules::reached)) {
            throw new Refused("step '" + stepId + "' has not run yet; there is nothing to run again from it");
        }
        var stepIds = downstreamOf(stepId, steps);
        var executions = steps.stream().filter(se -> stepIds.contains(se.getStepId())).toList();
        // A failure the retry does not reopen still fails the process the moment it runs again: the
        // flow would be ERROR again at once, having re-run work for nothing.
        var failedElsewhere = steps.stream()
                .filter(se -> !stepIds.contains(se.getStepId()))
                .filter(ProcessOperationRules::holdsTheFlow)
                .map(StepExecution::getStepId)
                .distinct()
                .toList();
        if (!failedElsewhere.isEmpty()) {
            throw new Refused("step(s) " + failedElsewhere + " also failed and are not downstream of '" + stepId
                    + "'; retry from a step both depend on, or retry or complete those first");
        }
        if (!ProcessStatus.ERROR.equals(process.getStatus())
                && executions.stream().anyMatch(se -> StepExecutionStatus.WAITING_ON_LOCK.equals(se.getStatus()))) {
            // Queued in a lock's wait queue: the grant would complete a step that has been reset. A
            // failed process left every queue when it failed, so this only concerns a live one.
            throw new Refused("a step downstream of '" + stepId + "' is waiting in a lock queue; wait for it or retry"
                    + " from a step after it");
        }
        var undoneGroups = io.mateu.workflow.domain.services.StepGroups.failures(steps).values().stream()
                .filter(failure -> steps.stream().anyMatch(se -> stepIds.contains(se.getStepId())
                        && stepOf(se) != null && failure.groupId().equals(stepOf(se).group())))
                .map(io.mateu.workflow.domain.services.StepGroups.Failure::groupId).toList();
        if (!undoneGroups.isEmpty()) {
            // What the group had done is undone and the flow is on its route: running its steps again would
            // build on work that is gone, beside that route.
            throw new Refused("group(s) " + undoneGroups + " failed, what they had done was compensated and the flow went"
                    + " on by their route; retry from a step after them, or restart the process");
        }
        var reopened = executions.stream().map(StepExecution::getId).collect(java.util.stream.Collectors.toSet());
        var inFlight = agentInFlight(allSteps.stream().filter(se -> reopened.contains(se.getId())
                || reopened.contains(se.getParentExecutionId())).toList());
        if (inFlight != null) {
            throw new Refused(inFlight);
        }
        return new RetryPlan(stepIds, executions);
    }

    /** A retry that cannot be carried out, and why. */
    public static class Refused extends RuntimeException {
        public Refused(String why) {
            super(why);
        }
    }

    /**
     * {@code stepId} and every step that depends on it, transitively: a step depends on another when
     * one of its preconditions (links, a JOIN's branches, a CHOICE's outgoing edge) names it, or when
     * it is that step's on-timeout route. Read from the steps frozen on the executions — the process's
     * real topology, runtime-injected steps included — not from today's definition.
     */
    public static Set<String> downstreamOf(String stepId, List<StepExecution> steps) {
        Map<String, Set<String>> successors = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (var se : steps) {
            if (!seen.add(se.getStepId())) {
                continue;
            }
            var step = stepOf(se);
            if (step == null) {
                continue;
            }
            for (var precondition : step.resolvedPreconditions()) {
                successors.computeIfAbsent(precondition.stepId(), k -> new LinkedHashSet<>()).add(step.id());
            }
            if (step.onTimeoutStepId() != null && !step.onTimeoutStepId().isBlank()) {
                successors.computeIfAbsent(step.id(), k -> new LinkedHashSet<>()).add(step.onTimeoutStepId());
            }
            // A USER_TASK's escalateTo is an on-timeout route the task may take.
            for (var target : step.escalationTargets()) {
                successors.computeIfAbsent(step.id(), k -> new LinkedHashSet<>()).add(target);
            }
        }
        var result = new LinkedHashSet<String>();
        var queue = new ArrayDeque<String>();
        queue.add(stepId);
        while (!queue.isEmpty()) {
            var current = queue.poll();
            if (result.add(current)) {
                queue.addAll(successors.getOrDefault(current, Set.of()));
            }
        }
        return result;
    }

    // ── Shared ───────────────────────────────────────────────────────────────────────────────────

    private static String live(Process process) {
        if (process.getStatus() == null || !LIVE.contains(process.getStatus())) {
            return "only a RUNNING, PAUSED or ERROR process is operated on by hand";
        }
        return null;
    }

    /**
     * Why the process's AGENT invocations hold every operation that moves a step: one of them is under review
     * (REVIEW_REQUIRED). Null when none is.
     */
    public static String agentUnderReview(List<StepExecution> steps) {
        return steps.stream()
                .filter(se -> StepExecutionStatus.REVIEW_REQUIRED.equals(se.getStatus()) && !se.isSuperseded())
                .findFirst()
                .map(se -> "the AGENT invocation of step '" + se.getStepId() + "' is under review (REVIEW_REQUIRED);"
                        + " only its runtime's correlated reconciliation releases it")
                .orElse(null);
    }

    /**
     * Why these executions cannot be completed, reset or re-dispatched by hand: one of them is an AGENT
     * invocation in flight (PENDING, RUNNING). Null when none is.
     */
    public static String agentInFlight(List<StepExecution> executions) {
        return executions.stream()
                .filter(se -> se.getInvocationId() != null && se.getStatus() != null
                        && se.getStatus().isInFlightAtAWorker() && !se.isSuperseded())
                .findFirst()
                .map(se -> "the AGENT invocation of step '" + se.getStepId() + "' is in flight; its runtime completes,"
                        + " fails or holds it — cancel the process to stop it")
                .orElse(null);
    }

    /**
     * A failed process whose saga is rolling back: a compensation is still to run or in flight, or its own
     * are done and the process is about to end COMPENSATED or COMPENSATION_FAILED (it waits for a child it
     * cut short to finish rolling back, or for the event that records the end).
     */
    public boolean rollbackUnderway(Process process, List<StepExecution> steps) {
        if (!ProcessStatus.ERROR.equals(process.getStatus())) {
            return false;
        }
        return compensationService.decide(process, steps).outcome() != CompensationService.Outcome.NONE;
    }

    // ── Retry, restart, retry a step ─────────────────────────────────────────────────────────────

    /** The rollback is read off the persisted steps, as the rollback itself reads it: no state of its own. */
    private static final CompensationService ROLLBACK = new CompensationService();

    /**
     * Whether a failed process is rolling back, read off its steps alone — {@link #rollbackUnderway} for a
     * caller that holds no instance of the rules.
     */
    public static boolean rollingBack(Process process, List<StepExecution> steps) {
        return ProcessStatus.ERROR.equals(process.getStatus()) && ROLLBACK.rollsBack(process, steps);
    }

    /**
     * Why a stopped process is not revived — by a retry, a restart, or the retry of one of its steps. Null
     * when it may be.
     *
     * <ul>
     *   <li>Its <b>saga rolls back, or rolled back</b>. A failed process with a completed compensable step is
     *       undone by the engine, and what a re-run would build on is being — or has been — undone: reviving
     *       it would end the process COMPLETED with its work reversed. That holds while the compensations run
     *       (ERROR), and for a process that was cancelled after its rollback had run (CANCELLED, as engines
     *       before 2.54 left a cancelled COMPENSATED process).</li>
     *   <li>A <b>later run took over its business key</b> ({@code businessKeyPolicy}): reviving this one would
     *       leave two live runs of one key.</li>
     * </ul>
     */
    public static String whyNotRevive(Process process, List<StepExecution> steps) {
        if (process.isBusinessKeyReleased()) {
            return "a later run took over its business key; that run is the one to operate on";
        }
        if (ROLLBACK.rollsBack(process, steps)) {
            return ProcessStatus.ERROR.equals(process.getStatus())
                    ? "its saga rollback is under way: the compensations are undoing what a re-run would build on,"
                    + " and it ends COMPENSATED or COMPENSATION_FAILED"
                    : "its saga rollback already ran: what a re-run would build on has been undone";
        }
        return null;
    }

    /**
     * Why one failed (ERROR or TIMEOUT) step execution is not run again on its own. Null when it may be.
     * Everything that holds the process ({@link #whyNotRevive}), and a failure the flow has <b>already
     * handled</b>: a timeout the step routes to its {@code onTimeoutStepId}, or a failure the step's group
     * recovers from and routes on ({@code onError}/{@code onTimeout}). The flow went down that route; running
     * the step again would also run the path the failure closed, and the process would reach both ends.
     */
    public static String whyNotRetryStep(Process process, StepExecution target, List<StepExecution> steps) {
        var held = whyNotRevive(process, steps);
        if (held != null) {
            return held;
        }
        if (alreadyHandled(target)) {
            return "the flow already went on from this failure, down the route that handles it"
                    + " (the step's onTimeout, or its group's onError/onTimeout)";
        }
        return io.mateu.workflow.domain.services.StepGroups.fallbackCompleted(target,
                io.mateu.workflow.domain.services.StepGroups.byStepId(StepExecutions.current(steps)))
                ? "the step is a compensation, and its fallback has undone what it could not" : null;
    }

    /** Whether the flow has a route for this failure, and took it: the failure does not hold the process. */
    public static boolean alreadyHandled(StepExecution failed) {
        return alreadyHandled(failed, stepOf(failed));
    }

    /** The same, were {@code step} the definition of the step that failed. */
    static boolean alreadyHandled(StepExecution failed, Step step) {
        if (!StepExecutionStatus.ERROR.equals(failed.getStatus()) && !StepExecutionStatus.TIMEOUT.equals(failed.getStatus())) {
            return false;
        }
        return step != null && !failed.isCleanupCompensation()
                && (!io.mateu.workflow.domain.services.StepGroups.isFinalFailure(failed, step)
                || io.mateu.workflow.domain.services.StepGroups.handledByGroup(failed, step));
    }

    /** A final failure that holds the flow: ERROR, or a TIMEOUT that does not route anywhere. */
    public static boolean blocksTheFlow(StepExecution se) {
        if (se.isCleanupCompensation()) {
            return false;
        }
        if (StepExecutionStatus.ERROR.equals(se.getStatus())) {
            return true;
        }
        if (StepExecutionStatus.TIMEOUT.equals(se.getStatus())) {
            var step = stepOf(se);
            return step == null || step.onTimeoutStepId() == null || step.onTimeoutStepId().isBlank();
        }
        return false;
    }

    /**
     * Whether a process that runs again fails at once for this failure, as the orchestrator decides it: final, and
     * with no route — of its own or its group's — the flow went on by.
     */
    public static boolean holdsTheFlow(StepExecution se) {
        return !se.isCleanupCompensation()
                && (StepExecutionStatus.ERROR.equals(se.getStatus()) || StepExecutionStatus.TIMEOUT.equals(se.getStatus()))
                && !alreadyHandled(se);
    }

    /** Whether the step has ever left the starting gate — run, or been sent to run. */
    static boolean reached(StepExecution se) {
        return switch (se.getStatus()) {
            // Dispatched before and reset since: it ran. Without a transaction, a run-again cut short after
            // resetting it is finished by asking for it again, which must not find a step that never ran.
            case CREATED -> se.getStartedAt() != null || se.getDispatchCount() > 0;
            // A branch not taken is CANCELLED without ever having started.
            case CANCELLED -> se.getStartedAt() != null;
            default -> true;
        };
    }

    /**
     * Forgets the clocks of these steps' groups that ran out: run again by an operator, the group gets its whole
     * time from now — against the old clock the step would time out the moment it started, on every retry.
     */
    public static Process restartExpiredGroupClocks(Process process, java.util.Collection<StepExecution> executions) {
        var expired = new LinkedHashSet<String>();
        for (var execution : executions) {
            var step = stepOf(execution);
            if (step == null || !step.inGroup() || step.groupSpec() == null || !step.groupSpec().hasTimeout()
                    || process.getVariables() == null) {
                continue;
            }
            var name = io.mateu.workflow.domain.services.StepGroups.startedAtVariable(step.group());
            process.getVariables().stream().filter(v -> name.equals(v.name()) && v.value() != null).findFirst()
                    .ifPresent(v -> {
                        try {
                            if (io.mateu.workflow.time.EngineClock.elapsed(java.time.LocalDateTime.parse(v.value().trim()),
                                    java.time.Duration.ofMillis(step.groupSpec().timeout()),
                                    io.mateu.workflow.time.EngineClock.now())) {
                                expired.add(name);
                            }
                        } catch (java.time.format.DateTimeParseException e) {
                            expired.add(name);
                        }
                    });
        }
        return expired.isEmpty() ? process : process.withVariables(new java.util.ArrayList<>(process.getVariables().stream()
                .filter(variable -> !expired.contains(variable.name())).toList()));
    }

    /** Whether the step is some other step's compensation. */
    static boolean isCompensation(StepExecution target, List<StepExecution> steps) {
        var seen = new HashSet<String>();
        for (var se : steps) {
            if (!seen.add(se.getStepId())) {
                continue;
            }
            var step = stepOf(se);
            if (step != null && target.getStepId().equals(step.compensationStepId())) {
                return true;
            }
        }
        return false;
    }

    static Step stepOf(StepExecution se) {
        try {
            return se.getStepJson() == null ? null : pojoFromJson(se.getStepJson(), Step.class);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
