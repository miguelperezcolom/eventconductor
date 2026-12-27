package io.mateu.workflow.domain.services;

import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepGroup;
import io.mateu.workflow.domain.aggregates.Variable;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

/**
 * Pure rules for step groups ({@link StepGroup}) and compensation fallbacks
 * ({@link Step#onErrorStepId()}), read off a process's step executions.
 *
 * <p>A <b>group failure</b> is a member step that failed for good — ERROR, or a TIMEOUT the step does not
 * route itself, or a TIMEOUT the group's own deadline caused. A group that has a route for it
 * <b>handles</b> it: the failure does not fail the process; the group recovers (its live members are
 * cancelled, its completed compensable members compensated) and, once <b>recovered</b>, the flow goes on
 * at the route.
 *
 * <p>A compensation that failed for good and declares a fallback is handled by that fallback for as long
 * as the fallback has not failed itself; once the fallback completes, what that compensation should have
 * undone counts as undone.
 *
 * <p>Everything here is derived from persisted state, so the orchestrator, the process status, the saga
 * and the recovery service can each ask on every event and agree.
 */
public final class StepGroups {

    /** The variable, kept on the process, holding when a group with a timeout started (ISO local date-time). */
    public static String startedAtVariable(String groupId) {
        return "__group." + groupId + ".startedAt";
    }

    /** Whether the name is a group's clock ({@link #startedAtVariable}) — the one engine variable kept on the process. */
    public static boolean isStartedAtVariable(String name) {
        return name != null && name.startsWith("__group.") && name.endsWith(".startedAt");
    }

    /**
     * {@code variables} with every group's start moved forward by {@code pause}: a paused process freezes
     * its groups' timeouts like every other clock, so on resume the start a group's deadline is counted
     * from moves by the time the process spent paused. The same list when it holds no group start.
     */
    public static List<Variable> shiftedBy(java.time.Duration pause, List<Variable> variables) {
        if (variables == null || variables.stream().noneMatch(StepGroups::isAGroupStart)) {
            return variables;
        }
        return variables.stream().map(variable -> {
            if (!isAGroupStart(variable)) {
                return variable;
            }
            try {
                return new Variable(variable.name(), io.mateu.workflow.time.EngineClock.plus(
                        java.time.LocalDateTime.parse(variable.value().trim()), pause).toString());
            } catch (RuntimeException e) {
                return variable;
            }
        }).collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
    }

    private static boolean isAGroupStart(Variable variable) {
        return variable.name() != null && variable.value() != null
                && variable.name().startsWith("__group.") && variable.name().endsWith(".startedAt");
    }

    /** The execution variable marking a TIMEOUT that the group's deadline, not the step's own limit, caused. */
    public static final String TIMED_OUT_BY_GROUP_VARIABLE = "__timedOutByGroup";

    static final Set<StepExecutionStatus> LIVE = Set.of(StepExecutionStatus.CREATED, StepExecutionStatus.PENDING,
            StepExecutionStatus.RUNNING, StepExecutionStatus.AWAITING_RETRY, StepExecutionStatus.WAITING_ON_LOCK);

    private static final Set<StepExecutionStatus> IN_FLIGHT = Set.of(StepExecutionStatus.PENDING,
            StepExecutionStatus.RUNNING, StepExecutionStatus.AWAITING_RETRY, StepExecutionStatus.WAITING_ON_LOCK);

    /** A failed group: its definition, the execution that failed it first, and where the flow goes once recovered. */
    public record Failure(String groupId, StepGroup group, StepExecution cause, boolean timedOut, String route) {
    }

    private StepGroups() {
    }

    // ------------------------------------------------------------------------------------ failures

    /** Whether the execution's TIMEOUT was caused by its group's deadline. */
    public static boolean timedOutByGroup(StepExecution execution) {
        return execution.getStatus() == StepExecutionStatus.TIMEOUT && execution.getVariables() != null
                && execution.getVariables().stream()
                .anyMatch(v -> TIMED_OUT_BY_GROUP_VARIABLE.equals(v.name()) && "true".equals(v.value()));
    }

    /**
     * Whether the execution ended in a final failure of the flow: ERROR, or TIMEOUT unless the step routes
     * its own timeout (a timeout its group's deadline caused is never the step's to route).
     */
    public static boolean isFinalFailure(StepExecution execution, Step step) {
        if (execution.getStatus() == StepExecutionStatus.ERROR) {
            return true;
        }
        if (execution.getStatus() != StepExecutionStatus.TIMEOUT) {
            return false;
        }
        if (timedOutByGroup(execution)) {
            return true;
        }
        return step == null || step.onTimeoutStepId() == null || step.onTimeoutStepId().isBlank();
    }

    /** Whether a step routes this TIMEOUT to its own on-timeout step (a group's deadline never does). */
    public static boolean routesItsOwnTimeout(StepExecution execution, Step step) {
        return execution.getStatus() == StepExecutionStatus.TIMEOUT && !timedOutByGroup(execution)
                && step != null && step.onTimeoutStepId() != null && !step.onTimeoutStepId().isBlank();
    }

    /** The failure of a group this execution is, with its route; null when it is none, or the group has no route for it. */
    public static Failure failureOf(StepExecution execution, Step step) {
        if (step == null || !step.inGroup() || step.groupSpec() == null || execution.isCleanupCompensation()
                || !isFinalFailure(execution, step)) {
            return null;
        }
        boolean timedOut = timedOutByGroup(execution);
        var route = step.groupSpec().routeFor(timedOut);
        return route == null ? null : new Failure(step.group(), step.groupSpec(), execution, timedOut, route);
    }

    /** Whether this final failure is handled by the group the step is in (the group has a route for it). */
    public static boolean handledByGroup(StepExecution execution, Step step) {
        return failureOf(execution, step) != null;
    }

    /** The groups that failed and handle it, by group id: the earliest failure of each. */
    public static Map<String, Failure> failures(List<StepExecution> current) {
        var failures = new LinkedHashMap<String, Failure>();
        current.stream()
                .sorted(Comparator.comparing(StepExecution::getFinishedAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .forEach(execution -> {
                    var failure = failureOf(execution, step(execution));
                    if (failure != null) {
                        failures.putIfAbsent(failure.groupId(), failure);
                    }
                });
        return failures;
    }

    // ------------------------------------------------------------------------------------ recovery

    /** The current executions of a group's steps. */
    static List<StepExecution> members(String groupId, List<StepExecution> current) {
        return current.stream().filter(execution -> {
            var step = step(execution);
            return step != null && groupId.equals(step.group());
        }).toList();
    }

    /**
     * Whether a failed group has recovered: nothing of it is still running or waiting, and every completed
     * run of its compensable steps is undone — by a completed run of its compensation, or by the fallback of
     * a compensation that failed.
     */
    public static boolean recovered(Failure failure, List<StepExecution> executions) {
        var current = StepExecutions.current(executions);
        var members = members(failure.groupId(), current);
        if (members.stream().anyMatch(m -> LIVE.contains(m.getStatus()))) {
            return false;
        }
        var byStepId = byStepId(current);
        for (var member : members) {
            var step = step(member);
            if (!compensable(step)) {
                continue;
            }
            var units = CompensationService.unitsOf(step.id(), executions);
            if (units.isEmpty() || CompensationService.notYetUndone(units, step, executions).isEmpty()) {
                continue;
            }
            var compensation = byStepId.get(step.compensationStepId());
            if (compensation == null && StepExecutions.leftWithoutNextPass(step.compensationStepId(), executions) != null) {
                return false; // it was about to run again, for this
            }
            if (compensation == null) {
                continue; // a dangling link: nothing can undo it, and waiting would wedge the flow
            }
            if (compensation.getStatus() == StepExecutionStatus.CANCELLED && compensation.getStartedAt() != null) {
                continue;
            }
            return false;
        }
        return true;
    }

    static boolean compensable(Step step) {
        return step != null && step.compensable() && step.compensationStepId() != null
                && !step.compensationStepId().isBlank();
    }

    // ------------------------------------------------------------------------- compensation fallbacks

    /** The fallback execution of a compensation execution, or null when its step declares none. */
    public static StepExecution fallbackOf(StepExecution compensation, Map<String, StepExecution> byStepId) {
        var step = step(compensation);
        return step != null && step.hasCompensationFallback() ? byStepId.get(step.onErrorStepId()) : null;
    }

    /**
     * The run that the compensation {@code fallback} stands in for failed to undo; null when that
     * compensation did not run over a recorded unit (it had nothing of its own to be given).
     */
    public static StepExecution failedUnitFor(StepExecution fallback, List<StepExecution> executions) {
        var compensation = StepExecutions.current(executions).stream()
                .filter(e -> e.getStatus() == StepExecutionStatus.ERROR || e.getStatus() == StepExecutionStatus.TIMEOUT)
                .filter(e -> e.isContainer() && e.compensatedUnitIdsInOrder() != null)
                .filter(e -> {
                    var step = step(e);
                    return step != null && step.hasCompensationFallback() && fallback.getStepId().equals(step.onErrorStepId());
                })
                .max(java.util.Comparator.comparing(StepExecution::getFinishedAt,
                        java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())))
                .orElse(null);
        if (compensation == null) {
            return null;
        }
        var unitIds = compensation.compensatedUnitIdsInOrder();
        return StepExecutions.iterationsOf(compensation, executions).stream()
                .filter(run -> run.getStatus() == StepExecutionStatus.ERROR || run.getStatus() == StepExecutionStatus.TIMEOUT)
                .filter(run -> run.getItemIndex() != null && run.getItemIndex() < unitIds.size())
                .findFirst()
                .flatMap(run -> executions.stream()
                        .filter(e -> e.getId().equals(unitIds.get(run.getItemIndex()))).findFirst())
                .orElse(null);
    }

    /** Whether a compensation failed for good and its fallback has completed. */
    public static boolean fallbackCompleted(StepExecution compensation, Map<String, StepExecution> byStepId) {
        if (compensation.getStatus() != StepExecutionStatus.ERROR && compensation.getStatus() != StepExecutionStatus.TIMEOUT) {
            return false;
        }
        var fallback = fallbackOf(compensation, byStepId);
        return fallback != null && fallback.getStatus() == StepExecutionStatus.COMPLETED;
    }

    /**
     * Whether a run of a compensation failed and its fallback did the undoing: the fallback completed, or the
     * run is history — a failed compensation only runs again, for other work, once its fallback has completed.
     */
    static boolean settledByFallback(StepExecution run, Map<String, StepExecution> byStepId) {
        if (run.isSuperseded()) {
            var step = step(run);
            return (run.getStatus() == StepExecutionStatus.ERROR || run.getStatus() == StepExecutionStatus.TIMEOUT)
                    && step != null && step.hasCompensationFallback()
                    && !StepExecution.LOOP_DISCARDED.equals(run.getLoopDecision());
        }
        return fallbackCompleted(run, byStepId);
    }

    /**
     * Whether this failed execution — a compensation, or one of its runs — is handled by its fallback: the
     * compensation declares one and that fallback has not failed or been cancelled.
     */
    public static boolean handledByFallback(StepExecution execution, Step step, Map<String, StepExecution> byStepId) {
        if (step == null || !step.hasCompensationFallback()
                || (execution.getStatus() != StepExecutionStatus.ERROR && execution.getStatus() != StepExecutionStatus.TIMEOUT)) {
            return false;
        }
        var fallback = byStepId.get(step.onErrorStepId());
        if (fallback == null) {
            return false;
        }
        var status = fallback.getStatus();
        return status != StepExecutionStatus.ERROR && status != StepExecutionStatus.TIMEOUT
                && status != StepExecutionStatus.CANCELLED;
    }

    /** Whether the fallback execution is still running or waiting to. */
    static boolean inFlight(StepExecution execution) {
        return execution != null && IN_FLIGHT.contains(execution.getStatus());
    }

    // ------------------------------------------------------------------------------------- helpers

    /** The current executions by step id. */
    public static Map<String, StepExecution> byStepId(List<StepExecution> current) {
        var byStepId = new HashMap<String, StepExecution>();
        for (var execution : current) {
            byStepId.put(execution.getStepId(), execution);
        }
        return byStepId;
    }

    public static Step step(StepExecution execution) {
        try {
            return pojoFromJson(execution.getStepJson(), Step.class);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
