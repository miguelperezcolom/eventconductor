package io.mateu.workflow.domain.services;

import io.mateu.workflow.domain.aggregates.JoinType;
import io.mateu.workflow.domain.aggregates.Precondition;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepType;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

/**
 * Cleans up after branches the flow abandoned, in a process that has <b>not</b> failed — the saga
 * rollback ({@link CompensationService}) covers a failed one. Two ways a branch is abandoned:
 *
 * <ul>
 *   <li><b>Another branch reached END.</b> The END cancels whatever was still waiting or running.
 *       A step it cancelled whose work completed anyway — the worker had already booked, the child
 *       process had already finished — reports COMPLETED after the process ended, and that work must
 *       be undone: it is compensated, always. With {@code compensateAbandoned: true} on the END, the
 *       compensable steps that completed <em>in time</em> on the branches it cut short are compensated
 *       too. A CONTINUE_AS_NEW, which ends its run, is an END in this; and a step group that had failed
 *       and was still undoing its work when the END came has the rest of it undone here.</li>
 *   <li><b>An XOR join went on with another branch</b> — only with {@code compensateLosers: true} on
 *       the join (without it the other branches run on, as they always have). The losing branches are
 *       cancelled where they stand, and every compensable step of theirs that completed, in time or
 *       late, is compensated.</li>
 * </ul>
 *
 * <p>A cleanup runs the step's compensation over the units to undo, newest first, one compensation at
 * a time, marked as a cleanup ({@link StepExecution#markCleanup(String)}): it does not move the process
 * status, it does not trigger a rollback, and if it fails it is an incident in the Errors tab, not a
 * failure of the process.
 *
 * <p>Pure: everything is derived from the persisted executions, so the caller may ask on every event —
 * what is already undone (a completed compensation run that covers the unit) is never undone twice.
 */
@Service
public class AbandonedBranchService {

    /** What to do now: steps to cancel (losing branches of a cleaning-up XOR join), and at most one cleanup to start. */
    public record Plan(List<StepExecution> toCancel, Cleanup cleanup) {
        static final Plan NOTHING = new Plan(List.of(), null);

        public boolean isEmpty() {
            return toCancel.isEmpty() && cleanup == null;
        }
    }

    /**
     * Run {@code compensation} — a CREATED execution, or a finished one to run again as a new pass — once
     * per unit, newest first.
     */
    public record Cleanup(StepExecution compensation, List<StepExecution> units, String reason) {
        public boolean runsAgain() {
            return compensation.getStatus() != StepExecutionStatus.CREATED;
        }
    }

    private static final Set<StepExecutionStatus> LIVE = Set.of(StepExecutionStatus.CREATED, StepExecutionStatus.PENDING,
            StepExecutionStatus.RUNNING, StepExecutionStatus.AWAITING_RETRY, StepExecutionStatus.WAITING_ON_LOCK);

    /** Whether there can be anything to clean up: a process that failed is rolled back instead. */
    public static boolean mayCleanUp(Process process) {
        return process.getStatus() == ProcessStatus.RUNNING || process.getStatus() == ProcessStatus.COMPLETED;
    }

    public Plan decide(Process process, List<StepExecution> executions) {
        if (!mayCleanUp(process)) {
            return Plan.NOTHING;
        }
        var current = StepExecutions.current(executions);
        Map<String, StepExecution> byStepId = new HashMap<>();
        Map<String, Step> steps = new HashMap<>();
        for (var execution : current) {
            byStepId.put(execution.getStepId(), execution);
            try {
                steps.put(execution.getStepId(), pojoFromJson(execution.getStepJson(), Step.class));
            } catch (RuntimeException e) {
                // A step whose JSON cannot be read takes no part in the graph.
            }
        }
        var graph = new Graph(steps);

        var failedGroups = StepGroups.failures(current).keySet();

        // Units to undo, by compensable step, with what abandoned them.
        Map<String, String> reasonByStep = new HashMap<>();
        Map<String, List<StepExecution>> unitsByStep = new HashMap<>();
        List<StepExecution> toCancel = new ArrayList<>();

        for (var execution : current) {
            var step = steps.get(execution.getStepId());
            if (step == null || execution.getStatus() != StepExecutionStatus.COMPLETED) {
                continue;
            }
            if (step.type() == StepType.JOIN && step.joinType() == JoinType.XOR && step.compensatesLosers()) {
                var losing = losingBranches(execution, step, byStepId, graph);
                var reason = "xor:" + step.id();
                for (var stepId : losing) {
                    var loser = byStepId.get(stepId);
                    if (loser != null && LIVE.contains(loser.getStatus())) {
                        toCancel.add(loser);
                    }
                }
                // Inside a loop the join fires once per pass, and a branch that loses this pass may have
                // won an earlier one: what it completed then is work the flow went on with, not a loser's.
                // Each pass's losers are that pass's own.
                lostPerPass(execution, step, losing, executions, graph).forEach((stepId, lost) ->
                        collect(stepId, steps, executions, reason, unitsByStep, reasonByStep, lost));
            }
            // A CONTINUE_AS_NEW ends its run as an END does.
            if (step.type() == StepType.END || step.type() == StepType.CONTINUE_AS_NEW) {
                var kept = graph.ancestorsInclusive(Set.of(step.id()));
                var endedAt = execution.getFinishedAt();
                var reason = "end:" + step.id();
                for (var stepId : steps.keySet()) {
                    if (failedGroups.contains(steps.get(stepId).group())) {
                        // A group that failed undoes its work, and the END came before it was done with it.
                        collect(stepId, steps, executions, reason, unitsByStep, reasonByStep, u -> true);
                    } else if (step.compensatesAbandoned() && !kept.contains(stepId) && graph.descendants(stepId).stream()
                            .map(byStepId::get)
                            .anyMatch(d -> d != null && d.getStatus() == StepExecutionStatus.CANCELLED)) {
                        // Opted in: what a branch the END cut short completed in time.
                        collect(stepId, steps, executions, reason, unitsByStep, reasonByStep, u -> true);
                    } else {
                        // Always: work that completed only after the END had cancelled it — wherever it
                        // sits, even on a path into the END (the losing link of an XOR join on the way).
                        collect(stepId, steps, executions, reason, unitsByStep, reasonByStep,
                                u -> endedAt != null && u.getFinishedAt() != null && u.getFinishedAt().isAfter(endedAt));
                    }
                }
            }
        }
        if (!toCancel.isEmpty()) {
            // Cancel first; the cleanup is decided on the next event, once nothing of those branches runs.
            return new Plan(toCancel, null);
        }
        if (unitsByStep.isEmpty()) {
            return Plan.NOTHING;
        }
        // One compensation at a time, as in a rollback.
        boolean anyCompensationInFlight = steps.values().stream()
                .map(Step::compensationStepId)
                .filter(id -> id != null && !id.isBlank())
                // A compensation's fallback is one of them.
                .flatMap(id -> steps.get(id) == null || steps.get(id).onErrorStepId() == null ? java.util.stream.Stream.of(id)
                        : java.util.stream.Stream.of(id, steps.get(id).onErrorStepId()))
                .map(byStepId::get)
                .anyMatch(c -> c != null && c.getStatus().keepsTheProcessInFlight());
        if (anyCompensationInFlight) {
            return Plan.NOTHING;
        }
        var left = new ArrayList<CompensationService.Compensable>();
        for (var entry : unitsByStep.entrySet()) {
            var step = steps.get(entry.getKey());
            var compensation = byStepId.get(step.compensationStepId());
            if (compensation == null) {
                // About to run again when the engine stopped (see StepExecutions#leftWithoutNextPass).
                compensation = StepExecutions.leftWithoutNextPass(step.compensationStepId(), executions);
                if (compensation == null) {
                    continue;
                }
                byStepId.put(compensation.getStepId(), compensation);
            }
            if ((compensation.getStatus() == StepExecutionStatus.ERROR || compensation.getStatus() == StepExecutionStatus.TIMEOUT)) {
                // It already failed: an incident for an operator, not something to retry on every event.
                continue;
            }
            var notUndone = CompensationService.notYetUndone(entry.getValue(), step, executions);
            if (notUndone.isEmpty()) {
                continue;
            }
            if (compensation.getStatus() == StepExecutionStatus.CANCELLED && compensation.getStartedAt() != null) {
                continue;
            }
            left.add(new CompensationService.Compensable(notUndone, step));
        }
        if (left.isEmpty()) {
            return Plan.NOTHING;
        }
        // The latest work is undone first, across steps, in the same order as a rollback.
        var next = CompensationService.reverseRuns(left).get(0);
        return new Plan(List.of(), new Cleanup(byStepId.get(next.step().compensationStepId()), next.units(),
                reasonByStep.get(next.step().id())));
    }

    /**
     * For each step on a branch that lost a pass of this XOR join, which of its units that pass lost.
     *
     * <p>A join outside any loop fired once: every unit of the steps that lost it. Inside a loop it fires
     * once per pass and its branches run once per pass with it, so each pass is judged with its own
     * executions — the pass's winner keeps its work, whatever a later pass decides, and a loser a looping
     * flow left behind before it was cleaned up is still undone. A step that does not run in step with
     * the join (it repeats on its own) cannot be paired with the join's passes: of that one, only what
     * it completed since the join last fired is undone.
     */
    private static Map<String, java.util.function.Predicate<StepExecution>> lostPerPass(
            StepExecution join, Step joinStep, Set<String> losingNow, List<StepExecution> executions, Graph graph) {
        Map<String, java.util.function.Predicate<StepExecution>> lost = new HashMap<>();
        var joinPasses = passesOf(join.getStepId(), executions);
        if (joinPasses.size() <= 1) {
            losingNow.forEach(stepId -> lost.put(stepId, unit -> true));
            return lost;
        }
        var firedBefore = joinPasses.stream()
                .filter(pass -> pass != join && pass.getStatus() == StepExecutionStatus.COMPLETED && pass.getFinishedAt() != null)
                .map(StepExecution::getFinishedAt).max(Comparator.naturalOrder()).orElse(null);
        java.util.function.Predicate<StepExecution> sinceItLastFired = unit -> !unit.isSuperseded() || firedBefore == null
                || (unit.getFinishedAt() != null && unit.getFinishedAt().isAfter(firedBefore));
        Map<String, Set<String>> lostRuns = new HashMap<>();
        Set<String> unpaired = new HashSet<>();
        for (int pass = 0; pass < joinPasses.size(); pass++) {
            var fired = joinPasses.get(pass);
            if (fired.getStatus() != StepExecutionStatus.COMPLETED) {
                continue;
            }
            Map<String, StepExecution> inThatPass = new HashMap<>();
            for (Precondition link : joinStep.resolvedPreconditions()) {
                var linkPasses = passesOf(link.stepId(), executions);
                if (linkPasses.size() == joinPasses.size()) {
                    inThatPass.put(link.stepId(), linkPasses.get(pass));
                }
            }
            var winner = fired == join ? null : winningLink(joinStep, inThatPass,
                    fired.getFinishedAt() != null ? fired.getFinishedAt() : fired.getStartedAt());
            var losing = fired == join ? losingNow : winner == null ? Set.<String>of() : branchesLosingTo(winner, joinStep, graph);
            for (var stepId : losing) {
                var passes = passesOf(stepId, executions);
                if (passes.size() == joinPasses.size()) {
                    lostRuns.computeIfAbsent(stepId, id -> new HashSet<>()).add(passes.get(pass).getId());
                } else if (fired == join) {
                    unpaired.add(stepId);
                }
            }
        }
        lostRuns.forEach((stepId, runs) -> lost.put(stepId,
                unit -> runs.contains(unit.isIteration() ? unit.getParentExecutionId() : unit.getId())));
        unpaired.forEach(stepId -> lost.put(stepId, sinceItLastFired));
        return lost;
    }

    /** A step's runs, one per loop pass, oldest first: no forEach iteration, nothing a restart discarded. */
    private static List<StepExecution> passesOf(String stepId, List<StepExecution> executions) {
        return executions.stream()
                .filter(e -> stepId.equals(e.getStepId()) && !e.isIteration()
                        && !StepExecution.LOOP_DISCARDED.equals(e.getLoopDecision()))
                .sorted(Comparator.comparing(StepExecution::getIteration))
                .toList();
    }

    private static void collect(String stepId, Map<String, Step> steps, List<StepExecution> executions, String reason,
                                Map<String, List<StepExecution>> unitsByStep, Map<String, String> reasonByStep,
                                java.util.function.Predicate<StepExecution> which) {
        var step = steps.get(stepId);
        if (step == null || !step.compensable() || step.compensationStepId() == null || step.compensationStepId().isBlank()) {
            return;
        }
        var units = CompensationService.unitsOf(stepId, executions).stream().filter(which).toList();
        if (units.isEmpty()) {
            return;
        }
        var merged = new LinkedHashSet<>(unitsByStep.getOrDefault(stepId, List.of()));
        merged.addAll(units);
        unitsByStep.put(stepId, merged.stream()
                .sorted(Comparator.comparing(StepExecution::getFinishedAt, Comparator.nullsFirst(Comparator.naturalOrder())).reversed())
                .toList());
        reasonByStep.putIfAbsent(stepId, reason);
    }

    /**
     * The steps of the branches an XOR join did not go on with.
     *
     * <p>Exactly one incoming link wins: the <b>first to complete</b> — the earliest {@code finishedAt}
     * among the links whose step had completed when the join fired, ties broken by the order the join
     * lists its links in. Every other link loses, whether its step was still running or had completed
     * too: on a single worker thread both branches routinely finish before the join is even looked at,
     * and "both completed in time" must not mean "both won" (neither would be cleaned up).
     *
     * <p>A branch's steps are the ancestors of a losing link's step, minus everything that also leads to
     * the winning link (the shared part upstream of the split), and minus any step that also leads
     * somewhere other than this join — that one is still needed by the rest of the flow.
     */
    static Set<String> losingBranches(StepExecution join, Step step, Map<String, StepExecution> byStepId, Graph graph) {
        var firedAt = join.getFinishedAt() != null ? join.getFinishedAt() : join.getStartedAt();
        var winner = winningLink(step, byStepId, firedAt);
        if (winner == null) {
            return Set.of();
        }
        return branchesLosingTo(winner, step, graph);
    }

    /**
     * The incoming link of an XOR join that wins: the first, among those whose step has completed (by
     * {@code firedAt}, when it is given), to have completed — ties broken by the join's own link order.
     * Null when no link has completed.
     */
    static String winningLink(Step join, Map<String, StepExecution> byStepId, java.time.LocalDateTime firedAt) {
        String winner = null;
        java.time.LocalDateTime winnerAt = null;
        for (Precondition link : join.resolvedPreconditions()) {
            var source = byStepId.get(link.stepId());
            if (source == null || source.getStatus() != StepExecutionStatus.COMPLETED) {
                continue;
            }
            var at = source.getFinishedAt();
            if (firedAt != null && at != null && at.isAfter(firedAt)) {
                continue; // completed after the join fired: it cannot have been the one the join went on with
            }
            if (winner == null || (at != null && (winnerAt == null || at.isBefore(winnerAt)))) {
                winner = link.stepId();
                winnerAt = at;
            }
        }
        return winner;
    }

    private static Set<String> branchesLosingTo(String winner, Step join, Graph graph) {
        Set<String> losers = new HashSet<>();
        for (Precondition link : join.resolvedPreconditions()) {
            losers.add(link.stepId());
        }
        losers.remove(winner);
        if (losers.isEmpty()) {
            return Set.of();
        }
        var shared = graph.ancestorsInclusive(Set.of(winner));
        Set<String> branch = new HashSet<>(graph.ancestorsInclusive(losers));
        branch.removeAll(shared);
        // Prune what also feeds something outside the branch and this join.
        boolean changed = true;
        while (changed) {
            changed = false;
            for (var stepId : List.copyOf(branch)) {
                for (var successor : graph.successors(stepId)) {
                    if (!branch.contains(successor) && !successor.equals(join.id())) {
                        branch.remove(stepId);
                        changed = true;
                        break;
                    }
                }
            }
        }
        return branch;
    }

    /**
     * Whether {@code stepId} sits on a branch that has already lost an XOR join with
     * {@code compensateLosers}: another incoming link of that join has completed first (see
     * {@link #losingBranches}), so whatever this step reports now cannot be the outcome the flow goes on
     * with. Its variables are then kept on its own run — where its compensation reads them (the booking
     * id to cancel) — instead of being written over the winner's on the process.
     */
    public static boolean isOnALosingBranch(String stepId, List<StepExecution> executions) {
        if (stepId == null || executions == null || executions.isEmpty()) {
            return false;
        }
        var current = StepExecutions.current(executions);
        Map<String, StepExecution> byStepId = new HashMap<>();
        Map<String, Step> steps = new HashMap<>();
        for (var execution : current) {
            byStepId.put(execution.getStepId(), execution);
            try {
                steps.put(execution.getStepId(), pojoFromJson(execution.getStepJson(), Step.class));
            } catch (RuntimeException e) {
                // A step whose JSON cannot be read takes no part in the graph.
            }
        }
        Graph graph = null;
        for (var join : steps.values()) {
            if (join.type() != StepType.JOIN || join.joinType() != JoinType.XOR || !join.compensatesLosers()) {
                continue;
            }
            var joinExecution = byStepId.get(join.id());
            java.time.LocalDateTime firedAt = null;
            if (joinExecution != null && joinExecution.getStatus() == StepExecutionStatus.COMPLETED) {
                firedAt = joinExecution.getFinishedAt() != null ? joinExecution.getFinishedAt() : joinExecution.getStartedAt();
            }
            var winner = winningLink(join, byStepId, firedAt);
            if (winner == null || winner.equals(stepId)) {
                continue;
            }
            if (graph == null) {
                graph = new Graph(steps);
            }
            if (branchesLosingTo(winner, join, graph).contains(stepId)) {
                return true;
            }
        }
        return false;
    }

    /** The definition's links, read off the steps' preconditions. */
    static final class Graph {
        private final Map<String, Set<String>> predecessors = new HashMap<>();
        private final Map<String, Set<String>> successors = new HashMap<>();

        Graph(Map<String, Step> steps) {
            steps.forEach((id, step) -> {
                for (var link : step.resolvedPreconditions()) {
                    predecessors.computeIfAbsent(id, k -> new LinkedHashSet<>()).add(link.stepId());
                    successors.computeIfAbsent(link.stepId(), k -> new LinkedHashSet<>()).add(id);
                }
            });
        }

        Set<String> successors(String stepId) {
            return successors.getOrDefault(stepId, Set.of());
        }

        Set<String> ancestorsInclusive(Set<String> from) {
            return walk(from, predecessors, true);
        }

        Set<String> descendants(String from) {
            return walk(Set.of(from), successors, false);
        }

        private static Set<String> walk(Set<String> from, Map<String, Set<String>> edges, boolean inclusive) {
            Set<String> seen = new HashSet<>();
            var queue = new ArrayDeque<String>(from);
            if (inclusive) {
                seen.addAll(from);
            }
            while (!queue.isEmpty()) {
                for (var next : edges.getOrDefault(queue.poll(), Set.of())) {
                    if (seen.add(next)) {
                        queue.add(next);
                    }
                }
            }
            return seen;
        }
    }
}
