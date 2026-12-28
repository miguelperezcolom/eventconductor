package io.mateu.workflow.domain.services;

import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

/**
 * Decides, from the current step executions of a process, which compensation to run next.
 *
 * <p>Implements process-level saga rollback: once a step has finally failed (its retries
 * exhausted), every step that <b>completed successfully</b> and declares a compensation is
 * compensated, sequentially, in <b>reverse execution order</b> (the latest-completed step is
 * undone first). The failed step itself is <b>not</b> compensated — its work never succeeded, so
 * there is nothing committed to undo. Compensation reverses work that happened; a step that ended
 * in ERROR or TIMEOUT triggers the rollback but is not part of it.
 *
 * <p>Pure and side-effect free: it derives the next action entirely from persisted state, so
 * the caller can invoke it on every terminal event and it stays idempotent under redelivery
 * and across restarts. The caller applies the decision (starts the returned compensation, or
 * marks the process COMPENSATED once the chain is done).
 */
@Service
public class CompensationService {

    public enum Outcome {
        /** The process has not failed, or it has nothing to compensate: do nothing. */
        NONE,
        /** Start {@link Decision#next()} — the next compensation in reverse execution order. */
        RUN,
        /** A compensation is already in flight: wait for its completion event. */
        WAITING,
        /** Every required compensation has completed: the process is fully rolled back. */
        DONE,
        /** A compensation itself failed (after its own retries): halt the chain. */
        FAILED,
        /**
         * The compensation of a step already ran (or was cancelled before it ever started, the
         * rollback having found nothing of that step to undo), and a run of the step it did not cover
         * has completed since — a forEach iteration, or a step on a parallel branch, that the engine
         * had cancelled and whose work won the race. Or the compensation is shared by several steps and
         * has undone another of them: it has this one's runs still to undo. Run it again, as a new pass of
         * {@link Decision#next()}, over just {@link Decision#units()}.
         */
        RUN_AGAIN
    }

    /**
     * @param next  the compensation to start, for {@link Outcome#RUN}
     * @param units what it undoes, newest first: the completed runs of the compensated step — one for
     *              an ordinary step (then {@code next} runs once, as it always did), one per completed
     *              iteration of a forEach or per completed pass of a loop (then {@code next} runs once
     *              per unit, see {@link #isMultiUnit()})
     * @param shared whether several steps or separate segments use this compensation. Each pass must
     *              record exactly which units it undoes, even when it undoes only one.
     */
    public record Decision(Outcome outcome, StepExecution next, List<StepExecution> units, boolean shared) {
        public Decision(Outcome outcome, StepExecution next, List<StepExecution> units) {
            this(outcome, next, units, false);
        }

        public Decision(Outcome outcome, StepExecution next) {
            this(outcome, next, List.of(), false);
        }

        static Decision of(Outcome outcome) {
            return new Decision(outcome, null, List.of(), false);
        }

        /**
         * Whether the compensation must run once per unit rather than once: there are several units, or
         * they are forEach iterations, or the compensation is {@code shared} — several steps name it, so
         * each run must record whose work it undoes (a single run records nothing, and would be taken as
         * having undone every step that names it).
         */
        public boolean isMultiUnit() {
            return shared || units.size() > 1 || units.stream().anyMatch(StepExecution::isIteration);
        }

        /**
         * Whether the compensation undoes one ordinary run that reported something. It runs once, as for a
         * run that reported nothing, but it must be given that report: a later step can have written over
         * it in the process.
         */
        public boolean isSingleWithOutput() {
            return !isMultiUnit() && units.size() == 1 && !units.get(0).output().isEmpty();
        }
    }

    /**
     * @param executions all step executions of a single process
     * @return what to do next to advance (or finish) the compensation of that process
     */
    public Decision decide(List<StepExecution> executions) {
        return decide(executions, false);
    }

    /**
     * The same, for {@code process}: one the engine asked to roll back from outside (its parent
     * cancelled it while it ran — see {@link io.mateu.workflow.domain.aggregates.Process#getRollbackReason()})
     * has failed even though none of its steps did, and its rollback ends ({@link Outcome#DONE}) even
     * when it has nothing to undo, so the process reaches COMPENSATED and its parent stops waiting on it.
     */
    public Decision decide(io.mateu.workflow.domain.aggregates.Process process, List<StepExecution> executions) {
        return decide(executions, process != null && process.isRollbackRequested());
    }

    /**
     * Whether {@code process} is being rolled back: it failed (or was asked to roll back) and has
     * something to undo, or was asked to roll back at all. The children it started and cut short roll
     * back with it.
     */
    public boolean rollsBack(io.mateu.workflow.domain.aggregates.Process process, List<StepExecution> executions) {
        if (process != null && process.isRollbackRequested()) {
            return true;
        }
        return decide(executions, false).outcome() != Outcome.NONE;
    }

    private Decision decide(List<StepExecution> executions, boolean rollbackRequested) {
        // The process's failure, its compensations and their progress are read off the current
        // execution of each step; the units of work to undo are every completed run.
        var current = StepExecutions.current(executions);
        Map<String, StepExecution> byStepId = new HashMap<>();
        for (var execution : current) {
            byStepId.put(execution.getStepId(), execution);
        }
        boolean failed = rollbackRequested || current.stream().anyMatch(execution -> failsTheProcess(execution, byStepId));
        if (!failed) {
            return Decision.of(Outcome.NONE);
        }

        // Every completed run, grouped by step: a top-level execution that completed (a loop's earlier
        // passes included), or a completed iteration of a forEach — the container is not a unit, its
        // iterations are, whether it went on to complete or failed after some of them did.
        var unitsByStep = new java.util.LinkedHashMap<String, List<StepExecution>>();
        for (var execution : executions) {
            if (!isUnit(execution)) {
                continue;
            }
            unitsByStep.computeIfAbsent(execution.getStepId(), k -> new java.util.ArrayList<>()).add(execution);
        }
        // A compensation run over several units is itself a container; its iterations are not units.
        executions.stream()
                .filter(e -> unitsByStep.containsKey(e.getStepId()) && !e.isIteration() && e.compensatedStepId() != null)
                .forEach(e -> unitsByStep.remove(e.getStepId()));

        // Steps that COMPLETED successfully and declare a compensation, ordered latest-completed
        // first so we undo them in reverse. A step that failed (ERROR/TIMEOUT) is deliberately
        // excluded: it committed nothing to undo, so compensating it would reverse work that never
        // happened — but the iterations of a forEach that did complete did commit theirs.
        var compensableSteps = unitsByStep.values().stream()
                .map(units -> new Compensable(newestFirst(units), step(units.get(0))))
                .filter(c -> c.step().compensable()
                        && c.step().compensationStepId() != null
                        && !c.step().compensationStepId().isBlank())
                .toList();
        var toCompensate = reverseRuns(compensableSteps);

        // A compensation several steps name: it undoes each of them in a run of its own (see Decision).
        var namedBy = new HashMap<String, Integer>();
        for (var execution : current) {
            try {
                var step = step(execution);
                if (step.compensable() && step.compensationStepId() != null && !step.compensationStepId().isBlank()) {
                    namedBy.merge(step.compensationStepId(), 1, Integer::sum);
                }
            } catch (RuntimeException e) {
                // A step that cannot be read names nothing.
            }
        }
        var sharedCompensations = namedBy.entrySet().stream().filter(entry -> entry.getValue() > 1)
                .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet());

        if (toCompensate.isEmpty()) {
            // Failed, but no compensable step ran: a plain error, not a rollback — unless the rollback
            // was asked for from outside, which is over as soon as there is nothing to undo.
            return Decision.of(rollbackRequested ? Outcome.DONE : Outcome.NONE);
        }

        // Walk in reverse execution order; the first compensation that is not yet COMPLETED
        // decides the outcome. Returning at that point enforces strict sequencing — only one
        // compensation is ever in flight, and the next starts only once the previous completes.
        // Strict sequencing holds for the re-runs below too: none starts while any compensation is
        // still in flight.
        boolean compensationInFlight = toCompensate.stream()
                .map(c -> byStepId.get(c.step().compensationStepId()))
                .anyMatch(c -> c != null && (IN_FLIGHT.contains(c.getStatus())
                        || IN_FLIGHT.contains(java.util.Optional.ofNullable(StepGroups.fallbackOf(c, byStepId))
                                .map(StepExecution::getStatus).orElse(StepExecutionStatus.CREATED))));
        var undone = new Undone(executions, toCompensate.stream()
                .map(c -> c.step().compensationStepId()).collect(java.util.stream.Collectors.toSet()));
        for (var compensable : toCompensate) {
            var compensation = byStepId.get(compensable.step().compensationStepId());
            if (compensation == null) {
                // About to run again when the engine stopped: what it was to undo is still there.
                var left = StepExecutions.leftWithoutNextPass(compensable.step().compensationStepId(), executions);
                var notUndone = left == null ? List.<StepExecution>of() : notYetUndone(compensable, undone);
                if (!notUndone.isEmpty()) {
                    return compensationInFlight ? Decision.of(Outcome.WAITING)
                            : new Decision(Outcome.RUN_AGAIN, left, notUndone);
                }
                // Dangling link (validated against at load time): skip defensively so one bad
                // reference cannot wedge the whole rollback.
                continue;
            }
            switch (compensation.getStatus()) {
                case COMPLETED -> {
                    // Undone — unless an iteration completed after the run was decided.
                    var notUndone = notYetUndone(compensable, undone);
                    if (!notUndone.isEmpty()) {
                        return compensationInFlight ? Decision.of(Outcome.WAITING)
                                : new Decision(Outcome.RUN_AGAIN, compensation, notUndone);
                    }
                }
                case CREATED -> {
                    // All of them, unless it ran before and was cancelled half way.
                    var notUndone = notYetUndone(compensable, undone);
                    if (!notUndone.isEmpty()) {
                        return new Decision(Outcome.RUN, compensation, notUndone,
                                sharedCompensations.contains(compensable.step().compensationStepId())
                                        || notUndone.size() < unitsByStep.get(compensable.execution().getStepId()).size());
                    }
                }
                // AWAITING_RETRY is a compensation waiting out its own backoff before retrying —
                // still in flight, so wait for it, exactly like PENDING/RUNNING.
                case PENDING, RUNNING, AWAITING_RETRY, WAITING_ON_LOCK -> { return Decision.of(Outcome.WAITING); }
                case CANCELLED -> {
                    // Cancelled without ever starting: the rollback ended finding nothing of this
                    // step to undo, and cancelled it with the other steps that never ran. A late
                    // iteration has given it something now.
                    // Only that: a unit that had completed before the compensation was cancelled was
                    // there to undo, and an operator's cancel stopped the rollback short of it.
                    var notUndone = compensation.getStartedAt() == null
                            ? notYetUndone(compensable, undone).stream()
                                    .filter(unit -> !completedBefore(unit, compensation)).toList()
                            : List.<StepExecution>of();
                    if (notUndone.isEmpty()) {
                        return Decision.of(Outcome.FAILED);
                    }
                    return compensationInFlight ? Decision.of(Outcome.WAITING)
                            : new Decision(Outcome.RUN_AGAIN, compensation, notUndone);
                }
                case ERROR, TIMEOUT -> {
                    if (compensation.isCleanupCompensation()) {
                        // A cleanup of an abandoned branch that failed earlier: already an incident in
                        // the Errors tab. The rollback does not halt on it — it undoes the rest.
                        continue;
                    }
                    // A compensation that declares a fallback has it run instead of halting the
                    // rollback; once the fallback completes, the rollback goes on with the next one.
                    var fallback = StepGroups.fallbackOf(compensation, byStepId);
                    if (fallback != null) {
                        switch (fallback.getStatus()) {
                            case CREATED -> { return new Decision(Outcome.RUN, fallback); }
                            case COMPLETED -> {
                                // It settles what the failed run was to undo, and only that: the work of
                                // another step that names this compensation is still there.
                                var notUndone = notYetUndone(compensable, undone);
                                if (notUndone.isEmpty()) {
                                    continue;
                                }
                                return compensationInFlight ? Decision.of(Outcome.WAITING)
                                        : new Decision(Outcome.RUN_AGAIN, compensation, notUndone);
                            }
                            case PENDING, RUNNING, AWAITING_RETRY, WAITING_ON_LOCK -> { return Decision.of(Outcome.WAITING); }
                            default -> { return Decision.of(Outcome.FAILED); }
                        }
                    }
                    return Decision.of(Outcome.FAILED);
                }
            }
        }
        return Decision.of(Outcome.DONE);
    }

    private static final java.util.Set<StepExecutionStatus> IN_FLIGHT = java.util.Set.of(
            StepExecutionStatus.PENDING, StepExecutionStatus.RUNNING,
            StepExecutionStatus.AWAITING_RETRY, StepExecutionStatus.WAITING_ON_LOCK);

    /**
     * The completed units of a compensable step that no completed run of its compensation covered,
     * newest first: forEach iterations, and ordinary runs — a step on a parallel branch whose late
     * COMPLETED arrived after the rollback had cancelled it. A run over several units records the
     * units it undid; a single run (an ordinary step's compensation, which runs once) and a run started
     * by an engine that did not record them covered every unit that had completed by the time it
     * started. A run that failed and whose fallback completed counts as one that undid its units, and one
     * that was cut short undid the units whose iteration completed.
     */
    private static List<StepExecution> notYetUndone(Compensable compensable, Undone undone) {
        return compensable.units().stream()
                .filter(unit -> !undone.covers(compensable.step().compensationStepId(), unit))
                .toList();
    }

    /**
     * What the compensation runs of a process have undone, read once per decision: a long loop has a run
     * per pass, and reading them all again for each pass made its rollback slower with every one.
     */
    private static final class Undone {
        /** By compensation: the runs that did their work, with what each says it undid. */
        private final Map<String, Runs> byCompensation = new HashMap<>();

        /** The units recorded by id, and the runs that recorded none and are told by their timing. */
        private record Runs(java.util.Set<String> unitIds, List<Timed> timed) {
        }

        /** @param of the step it compensated; null for a single run, which covers any step that names it */
        private record Timed(StepExecution run, String of) {
        }

        Undone(List<StepExecution> executions, java.util.Set<String> compensations) {
            var byStepId = StepGroups.byStepId(StepExecutions.current(executions));
            for (var run : executions) {
                if (!compensations.contains(run.getStepId()) || run.isIteration()
                        // Of a run of the process a restart threw away: a step keeps its id when it runs again.
                        || StepExecution.LOOP_DISCARDED.equals(run.getLoopDecision())) {
                    continue;
                }
                if (run.getStatus() != StepExecutionStatus.COMPLETED && !StepGroups.settledByFallback(run, byStepId)) {
                    addWhatItGotTo(run, executions);
                    continue;
                }
                var of = run.compensatedStepId();
                boolean container = run.isContainer();
                if (of == null && container) {
                    continue;
                }
                var runs = byCompensation.computeIfAbsent(run.getStepId(),
                        k -> new Runs(new java.util.HashSet<>(), new java.util.ArrayList<>()));
                var ids = container ? run.compensatedUnitIds() : null;
                if (ids != null) {
                    runs.unitIds().addAll(ids);
                } else {
                    runs.timed().add(new Timed(run, of));
                }
            }
        }

        private void addWhatItGotTo(StepExecution cutShort, List<StepExecution> executions) {
            var ids = cutShort.compensatedUnitIdsInOrder();
            if (ids == null) {
                return;
            }
            StepExecutions.iterationsOf(cutShort, executions).stream()
                    .filter(run -> run.getStatus() == StepExecutionStatus.COMPLETED && run.getItemIndex() < ids.size())
                    .forEach(run -> byCompensation.computeIfAbsent(cutShort.getStepId(),
                            k -> new Runs(new java.util.HashSet<>(), new java.util.ArrayList<>()))
                            .unitIds().add(ids.get(run.getItemIndex())));
        }

        boolean covers(String compensationStepId, StepExecution unit) {
            var runs = byCompensation.get(compensationStepId);
            return runs != null && (runs.unitIds().contains(unit.getId()) || runs.timed().stream()
                    .anyMatch(timed -> (timed.of() == null || timed.of().equals(unit.getStepId()))
                            && CompensationService.coversByTime(timed.run(), unit)));
        }
    }

    private static boolean completedBefore(StepExecution unit, StepExecution cancelled) {
        return unit.getFinishedAt() != null && cancelled.getFinishedAt() != null
                && unit.getFinishedAt().isBefore(cancelled.getFinishedAt());
    }

    private static boolean coversByTime(StepExecution run, StepExecution unit) {
        if (!run.isContainer() && (run.getStartedAt() == null || unit.getFinishedAt() == null)) {
            // A single run whose timing cannot be compared: taken as covering, as every completed
            // compensation was before late completions were kept.
            return true;
        }
        return unit.getFinishedAt() != null && run.getStartedAt() != null
                && !unit.getFinishedAt().isAfter(run.getStartedAt());
    }

    /**
     * Whether an execution is a unit of work a compensation undoes: a run that completed — a top-level
     * execution (a loop's earlier passes included) or a live forEach iteration; never a container,
     * whose iterations are the units, nor a pass a restart or migration discarded.
     */
    static boolean isUnit(StepExecution execution) {
        return succeeded(execution.getStatus())
                && !StepExecution.LOOP_DISCARDED.equals(execution.getLoopDecision())
                && !(execution.isIteration() && execution.isSuperseded())
                && !(!execution.isIteration() && execution.isContainer());
    }

    /** The completed units of {@code stepId}, newest first. */
    static List<StepExecution> unitsOf(String stepId, List<StepExecution> executions) {
        return newestFirst(executions.stream().filter(e -> stepId.equals(e.getStepId()) && isUnit(e)).toList());
    }

    /** The same, for a step and its units, outside a rollback decision. */
    static List<StepExecution> notYetUndone(List<StepExecution> units, Step step, List<StepExecution> executions) {
        return units.isEmpty() ? List.of() : notYetUndone(new Compensable(units, step), new Undone(executions, java.util.Set.of(step.compensationStepId())));
    }

    private static List<StepExecution> newestFirst(List<StepExecution> units) {
        return units.stream()
                .sorted(Comparator.comparing(StepExecution::getFinishedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(StepExecution::getIteration)
                        .thenComparing(e -> e.getItemIndex() == null ? 0 : e.getItemIndex())
                        .reversed())
                .toList();
    }

    /**
     * A loop can complete A1 B1 A2 B2. Only adjacent units of one step can share a run:
     * undoing B2 and B1 together would skip over A2. Keep the existing per-step tie breakers.
     */
    static List<Compensable> reverseRuns(List<Compensable> steps) {
        if (steps.size() < 2) {
            return steps;
        }
        var ordered = steps.stream()
                .flatMap(c -> c.units().stream().map(unit -> new Compensable(List.of(unit), c.step())))
                .sorted(REVERSE_EXECUTION_ORDER)
                .toList();
        var runs = new java.util.ArrayList<Compensable>();
        for (int i = 0; i < ordered.size();) {
            var first = ordered.get(i);
            var units = new java.util.ArrayList<StepExecution>();
            do {
                units.add(ordered.get(i++).execution());
            } while (i < ordered.size() && first.execution().getStepId().equals(ordered.get(i).execution().getStepId()));
            runs.add(new Compensable(List.copyOf(units), first.step()));
        }
        return runs;
    }

    /** A compensable step and its completed units, newest first — the first is the one ordered by. */
    record Compensable(List<StepExecution> units, Step step) {
        StepExecution execution() {
            return units.get(0);
        }
    }

    // finishedAt DESC (latest-completed first), tie-broken by definition order DESC. finishedAt
    // is always set for a COMPLETED step (the terminal status stamps it); nullsFirst is defensive.
    private static final Comparator<Compensable> REVERSE_EXECUTION_ORDER = Comparator
            .comparing((Compensable c) -> c.execution().getFinishedAt(),
                    Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparingLong(c -> c.execution().getOrder())
            .reversed();

    private static boolean isFailure(StepExecutionStatus status) {
        return status == StepExecutionStatus.ERROR || status == StepExecutionStatus.TIMEOUT;
    }

    /**
     * A final failure that fails the process. A TIMEOUT the step routes to its
     * {@code onTimeoutStepId} is not one: the flow carries on down that route, so rolling the saga
     * back as well would both compensate and finish the process (the orchestrator and the process
     * status already treat a routed timeout as handled — this must agree with them).
     */
    private static boolean failsTheProcess(StepExecution execution, Map<String, StepExecution> byStepId) {
        if (!isFailure(execution.getStatus()) || execution.isCleanupCompensation()) {
            // A cleanup compensation that failed is an incident, not a failure of the process.
            return false;
        }
        Step step;
        try {
            step = step(execution);
        } catch (RuntimeException e) {
            return true;
        }
        // A routed timeout carries on down its route; a failure its group handles is recovered and routed
        // on by the group; a failed compensation with a live fallback is the fallback's to handle.
        return StepGroups.isFinalFailure(execution, step)
                && !StepGroups.handledByGroup(execution, step)
                && !StepGroups.handledByFallback(execution, step, byStepId);
    }

    private static boolean succeeded(StepExecutionStatus status) {
        return status == StepExecutionStatus.COMPLETED;
    }

    private static Step step(StepExecution execution) {
        return pojoFromJson(execution.getStepJson(), Step.class);
    }
}
