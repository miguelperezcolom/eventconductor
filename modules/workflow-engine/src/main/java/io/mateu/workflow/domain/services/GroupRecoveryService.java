package io.mateu.workflow.domain.services;

import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Decides what to do next to recover a failed step group ({@link io.mateu.workflow.domain.aggregates.StepGroup})
 * in a process that has not failed as a whole.
 *
 * <p>In order: cancel what of the group is still running or waiting; then compensate, newest first and one
 * compensation at a time, every completed run of the group's compensable steps; a compensation that fails
 * for good and declares a fallback has its fallback started instead, and once that completes the next one
 * goes on. When nothing is left the group has recovered ({@link StepGroups#recovered}) and the orchestrator
 * starts the group's route.
 *
 * <p>Pure: derived from persisted state on every event, so a redelivered event decides the same thing.
 */
@Service
public class GroupRecoveryService {

    /**
     * What to do now. At most one of: steps to cancel; a compensation to run over {@code units} (a CREATED
     * one, or a finished one to run again as a new pass, {@link #runsAgain()}); a fallback to start.
     */
    public record Plan(String groupId, List<StepExecution> toCancel, StepExecution compensation,
                       List<StepExecution> units, StepExecution fallback) {
        static final Plan NOTHING = new Plan(null, List.of(), null, List.of(), null);

        public boolean isEmpty() {
            return toCancel.isEmpty() && compensation == null && fallback == null;
        }

        public boolean runsAgain() {
            return compensation != null && compensation.getStatus() != StepExecutionStatus.CREATED;
        }
    }

    public Plan decide(Process process, List<StepExecution> executions) {
        if (process == null || process.getStatus() != ProcessStatus.RUNNING || process.isRollbackRequested()) {
            // A process that failed as a whole is rolled back by the saga, which undoes the groups too.
            return Plan.NOTHING;
        }
        var current = StepExecutions.current(executions);
        var failures = StepGroups.failures(current);
        if (failures.isEmpty()) {
            return Plan.NOTHING;
        }
        // 1. Stop what of the failed groups is still running or waiting.
        for (var failure : failures.values()) {
            var live = StepGroups.members(failure.groupId(), current).stream()
                    .filter(m -> StepGroups.LIVE.contains(m.getStatus()))
                    .toList();
            if (!live.isEmpty()) {
                return new Plan(failure.groupId(), live, null, List.of(), null);
            }
        }
        var byStepId = StepGroups.byStepId(current);
        // 2. One compensation (or fallback) at a time, process-wide.
        boolean anyInFlight = current.stream().anyMatch(execution -> {
            var step = StepGroups.step(execution);
            return StepGroups.inFlight(execution) && (step != null && step.hasCompensationFallback()
                    || isCompensationOrFallback(execution.getStepId(), current));
        });
        if (anyInFlight) {
            return Plan.NOTHING;
        }
        for (var failure : failures.values()) {
            var plan = nextUndo(failure, executions, current, byStepId);
            if (plan != null) {
                return plan;
            }
        }
        return Plan.NOTHING;
    }

    /** The next compensation or fallback to start for a failed group, or null when there is none to start now. */
    private Plan nextUndo(StepGroups.Failure failure, List<StepExecution> executions, List<StepExecution> current,
                          java.util.Map<String, StepExecution> byStepId) {
        record Entry(io.mateu.workflow.domain.aggregates.Step step, List<StepExecution> notUndone) {
        }
        var entries = new ArrayList<Entry>();
        for (var member : StepGroups.members(failure.groupId(), current)) {
            var step = StepGroups.step(member);
            if (!StepGroups.compensable(step)) {
                continue;
            }
            var units = CompensationService.unitsOf(step.id(), executions);
            var notUndone = units.isEmpty() ? List.<StepExecution>of()
                    : CompensationService.notYetUndone(units, step, executions);
            if (!notUndone.isEmpty()) {
                entries.add(new Entry(step, notUndone));
            }
        }
        // Newest work first, across the group's steps; steps that finished at the same instant (a frozen test
        // clock, a coarse one) by definition order, the later first — as a whole-process rollback does.
        entries.sort(Comparator.comparing((Entry e) -> e.notUndone().get(0).getFinishedAt(),
                        Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparingLong(e -> e.notUndone().get(0).getOrder())
                .reversed());
        for (var entry : entries) {
            var compensation = byStepId.get(entry.step().compensationStepId());
            if (compensation == null) {
                continue;
            }
            switch (compensation.getStatus()) {
                case CREATED, COMPLETED -> {
                    return new Plan(failure.groupId(), List.of(), compensation, entry.notUndone(), null);
                }
                case CANCELLED -> {
                    if (compensation.getStartedAt() == null) {
                        return new Plan(failure.groupId(), List.of(), compensation, entry.notUndone(), null);
                    }
                }
                case ERROR, TIMEOUT -> {
                    var fallback = StepGroups.fallbackOf(compensation, byStepId);
                    if (fallback == null) {
                        // No plan B: the failed compensation fails the process, whose rollback stops on it.
                        return null;
                    }
                    switch (fallback.getStatus()) {
                        case CREATED -> {
                            return new Plan(failure.groupId(), List.of(), null, List.of(), fallback);
                        }
                        case COMPLETED -> {
                            // It settled what the failed run was to undo, and only that (notYetUndone leaves it
                            // out): what is left here is other work of this compensation, so it runs again.
                            return new Plan(failure.groupId(), List.of(), compensation, entry.notUndone(), null);
                        }
                        default -> {
                            return null;
                        }
                    }
                }
                default -> {
                    return null; // in flight
                }
            }
        }
        return null;
    }

    /** Whether {@code stepId} is some step's compensation, or some compensation's fallback. */
    private static boolean isCompensationOrFallback(String stepId, List<StepExecution> current) {
        for (var execution : current) {
            var step = StepGroups.step(execution);
            if (step == null) {
                continue;
            }
            if (stepId.equals(step.compensationStepId()) || stepId.equals(step.onErrorStepId())) {
                return true;
            }
        }
        return false;
    }
}
