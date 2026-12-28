package io.mateu.workflow.domain.services;

import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.Variable;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The critical sections of a process: what runs from a LOCK step up to the UNLOCK of the same lock, or to the end
 * of the flow without one.
 *
 * <p>A process that fails or is cancelled gives its locks up. Picked up again inside a section, its LOCK step is
 * behind it and will not run, so the engine sends the LOCK back to wait for its lock
 * ({@link StepExecution#retakeLock}); until it has it, no step of the section starts ({@link #heldSteps}).
 *
 * <p>All of it works on the current executions, one per step.
 */
public final class LockSections {

    private static final Set<StepType> NO_WORK = EnumSet.of(StepType.UNLOCK, StepType.JOIN, StepType.FORK,
            StepType.END, StepType.CONTINUE_AS_NEW);

    private LockSections() {
    }

    /**
     * The LOCK steps whose section the process is still in, with work left to do there: the ones it must hold before
     * it goes on. A LOCK that was waiting to take its lock again counts, whatever became of the wait.
     */
    public static List<StepExecution> open(Process process, List<StepExecution> current) {
        return current.stream().filter(execution -> {
            var step = StepGroups.step(execution);
            if (step == null || step.type() != StepType.LOCK) {
                return false;
            }
            return inside(execution, step, process, current) && workLeft(execution, step, process, current);
        }).toList();
    }

    /**
     * The LOCK steps whose lock the process had when it stopped: taken, and not let go by an UNLOCK since. What it
     * does now, undoing included, it does inside their sections. In the order they were taken.
     */
    public static List<StepExecution> held(Process process, List<StepExecution> current) {
        return current.stream().filter(execution -> {
            var step = StepGroups.step(execution);
            return step != null && step.type() == StepType.LOCK && inside(execution, step, process, current);
        }).sorted(java.util.Comparator.comparing(StepExecution::getFinishedAt,
                java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder()))
                .thenComparingLong(StepExecution::getOrder)).toList();
    }

    private static boolean inside(StepExecution lock, Step step, Process process, List<StepExecution> current) {
        return lock.getStatus() == StepExecutionStatus.COMPLETED ? !closed(lock, step, process, current)
                : lock.isRetakingItsLock();
    }

    /** The ids of the steps that may not start: a LOCK before them is waiting to take its lock again. */
    public static Set<String> heldSteps(Process process, List<StepExecution> current) {
        var held = new LinkedHashSet<String>();
        for (var execution : current) {
            if (waitsAgain(execution)) {
                held.addAll(sectionOf(execution, StepGroups.step(execution), process, current));
            }
        }
        if (!held.isEmpty()) {
            current.stream().filter(execution -> {
                var step = StepGroups.step(execution);
                return step != null && (step.type() == StepType.END || step.type() == StepType.CONTINUE_AS_NEW);
            }).map(StepExecution::getStepId).forEach(held::remove);
        }
        return held;
    }

    /**
     * Whether a LOCK that takes its lock again has to let another go first: the one whose section it is in. Taken in
     * another order than the flow takes them, two processes could each hold the lock the other waits for.
     */
    public static boolean waitsItsTurn(StepExecution lock, Process process, List<StepExecution> current) {
        return waitsBehind(lock, process, current) > 0;
    }

    /** How many LOCKs that take their lock again this one, taking its own again, goes after. */
    public static long waitsBehind(StepExecution lock, Process process, List<StepExecution> current) {
        return !waitsAgain(lock) ? 0 : current.stream()
                .filter(other -> !other.getId().equals(lock.getId()) && waitsAgain(other))
                .filter(other -> sectionOf(other, StepGroups.step(other), process, current).contains(lock.getStepId()))
                .count();
    }

    /** Whether the flow takes {@code lock} inside the section of {@code other}: only once it has that one. */
    public static boolean isInside(StepExecution lock, StepExecution other, Process process, List<StepExecution> current) {
        return sectionOf(other, StepGroups.step(other), process, current).contains(lock.getStepId());
    }

    /** The name of a step's lock: its own, or the definition's id. */
    public static String nameOf(Step step, StepExecution execution) {
        return step.lockName() != null && !step.lockName().isBlank() ? step.lockName() : execution.getWorkflowDefinitionId();
    }

    /** The key of a LOCK or UNLOCK step: read from the variables it started with, which may have changed since. */
    public static String keyOf(Step step, StepExecution execution, Process process) {
        var frozen = execution.getVariables() == null ? List.<Variable>of() : execution.getVariables().stream()
                .filter(variable -> !StepExecution.RETAKING_LOCK_VARIABLE.equals(variable.name())).toList();
        return LockKeyResolver.resolve(step, frozen.isEmpty() ? process : process.withVariables(frozen));
    }

    private static boolean waitsAgain(StepExecution execution) {
        return execution.getStatus() == StepExecutionStatus.WAITING_ON_LOCK && execution.isRetakingItsLock();
    }

    /** Whether an UNLOCK of the same lock has run since this LOCK took it. */
    public static boolean closed(StepExecution lock, Step step, Process process, List<StepExecution> current) {
        var name = nameOf(step, lock);
        var key = keyOf(step, lock, process);
        return current.stream().anyMatch(execution -> {
            if (execution.getStatus() != StepExecutionStatus.COMPLETED) {
                return false;
            }
            var other = StepGroups.step(execution);
            return isUnlockOf(other, execution, name, key, process) && ranAfter(execution, lock, process, current);
        });
    }

    private static boolean isUnlockOf(Step other, StepExecution execution, String name, String key, Process process) {
        return other != null && other.type() == StepType.UNLOCK && name.equals(nameOf(other, execution))
                && Objects.equals(key, keyOf(other, execution, process));
    }

    private static boolean ranAfter(StepExecution unlock, StepExecution lock, Process process, List<StepExecution> current) {
        LocalDateTime released = unlock.getFinishedAt();
        LocalDateTime taken = lock.getFinishedAt();
        if (released != null && taken != null && !released.equals(taken)) {
            return released.isAfter(taken);
        }
        return sectionOf(lock, StepGroups.step(lock), process, current).contains(unlock.getStepId());
    }

    /** Whether any of these steps does work inside the section of {@code lock}. */
    public static boolean workInside(StepExecution lock, java.util.Collection<String> stepIds, Process process,
                                     List<StepExecution> current) {
        var section = sectionOf(lock, StepGroups.step(lock), process, current);
        return current.stream().anyMatch(execution -> section.contains(execution.getStepId())
                && stepIds.contains(execution.getStepId()) && doesWork(execution));
    }

    private static boolean doesWork(StepExecution execution) {
        var step = StepGroups.step(execution);
        return step == null || !NO_WORK.contains(step.type());
    }

    private static boolean workLeft(StepExecution lock, Step step, Process process, List<StepExecution> current) {
        var section = sectionOf(lock, step, process, current);
        return current.stream().anyMatch(execution -> section.contains(execution.getStepId())
                && (!execution.getStatus().isTerminal() || execution.wasStoppedByTheFailure()) && doesWork(execution));
    }

    /** The ids of the steps after a LOCK, up to and with the UNLOCKs of its lock. */
    private static Set<String> sectionOf(StepExecution lock, Step lockStep, Process process, List<StepExecution> current) {
        var name = nameOf(lockStep, lock);
        var key = keyOf(lockStep, lock, process);
        Map<String, Set<String>> successors = new HashMap<>();
        Set<String> unlocks = new LinkedHashSet<>();
        for (var execution : current) {
            var step = StepGroups.step(execution);
            if (step == null) {
                continue;
            }
            for (var precondition : step.resolvedPreconditions()) {
                successors.computeIfAbsent(precondition.stepId(), k -> new LinkedHashSet<>()).add(step.id());
            }
            var routes = successors.computeIfAbsent(step.id(), k -> new LinkedHashSet<>());
            routes.add(step.onTimeoutStepId());
            routes.addAll(step.escalationTargets());
            if (step.inGroup() && step.groupSpec() != null) {
                routes.add(step.groupSpec().routeFor(false));
                routes.add(step.groupSpec().routeFor(true));
            }
            if (isUnlockOf(step, execution, name, key, process)) {
                unlocks.add(step.id());
            }
        }
        var section = new LinkedHashSet<String>();
        var queue = new ArrayDeque<>(successors.getOrDefault(lock.getStepId(), Set.of()).stream()
                .filter(Objects::nonNull).toList());
        while (!queue.isEmpty()) {
            var id = queue.poll();
            if (id.isBlank() || id.equals(lock.getStepId()) || !section.add(id) || unlocks.contains(id)) {
                continue;
            }
            successors.getOrDefault(id, Set.of()).stream().filter(Objects::nonNull).forEach(queue::add);
        }
        return section;
    }
}
