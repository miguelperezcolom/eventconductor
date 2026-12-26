package io.mateu.workflow.domain.services;

import io.mateu.workflow.domain.aggregates.StepExecution;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Views over a process's step executions now that a step can have more than one: the passes of a
 * loop and the iterations of a forEach.
 *
 * <p>The <em>current</em> view — top-level executions that no later pass superseded — has exactly one
 * execution per step, as the whole engine had before, and is what the orchestrator, the process
 * status and the saga reason over. Iterations hang off their container and passes are history.
 */
public final class StepExecutions {

    /** Whether this is the step's execution in force: not an iteration, not a superseded pass. */
    public static boolean isCurrent(StepExecution execution) {
        return !execution.isSuperseded() && execution.getParentExecutionId() == null;
    }

    /** The current executions, one per step. */
    public static List<StepExecution> current(List<StepExecution> executions) {
        return executions.stream().filter(StepExecutions::isCurrent).toList();
    }

    /**
     * What one run of a compensation over several units sees laid over the process: for a forEach
     * iteration, its item and index and everything it reported (the reservation id to release); for a
     * loop's pass, everything that pass reported and {@code iteration}, the 1-based number of the pass;
     * for an ordinary step that ran once, what it reported and nothing else.
     *
     * @param run the compensation's container (see {@link StepExecution#reportsToProcess()})
     */
    public static java.util.Map<String, String> compensationScope(StepExecution unit, StepExecution run) {
        if (run.reportsToProcess() && !unit.isIteration()) {
            // The one run of an ordinary step: there is no pass to number, and `iteration` may be a
            // variable of the process.
            var reported = new java.util.LinkedHashMap<String, String>(unit.output());
            reported.put(StepExecution.PLAIN_SCOPE, "true");
            return reported;
        }
        var scope = new java.util.LinkedHashMap<String, String>();
        if (unit.isIteration()) {
            scope.putAll(unit.scope());
            scope.putAll(unit.output());
        } else {
            // What an ordinary run reported went to the process variables, which describe the last pass
            // by now; the run of a compensable step keeps its own report too (see
            // StepExecution#keepOutputForCompensation, #completeAfterCancellation), and that is what its
            // compensation needs (the booking id to cancel). Empty for a run that reported nothing.
            scope.putAll(unit.output());
            scope.put("iteration", String.valueOf(unit.getIteration() + 1));
        }
        return scope;
    }

    /** The live (not superseded) iterations of a container, in item order. */
    public static List<StepExecution> iterationsOf(StepExecution container, List<StepExecution> executions) {
        return executions.stream()
                .filter(e -> container.getId().equals(e.getParentExecutionId()) && !e.isSuperseded())
                .sorted(Comparator.comparing(StepExecution::getItemIndex, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    /** The execution of {@code stepId} that is in force, or null. */
    public static StepExecution currentOf(String stepId, List<StepExecution> executions) {
        return executions.stream()
                .filter(e -> isCurrent(e) && Objects.equals(stepId, e.getStepId()))
                .findFirst()
                .orElse(null);
    }

    /**
     * The last pass of a step that was superseded and has no next one, or null. Each pass is its own document:
     * without a transaction around both writes (MongoDB) the engine can stop between superseding a pass and
     * storing the next. The next one is still due. A pass a restart or a migration discarded has none.
     */
    public static StepExecution leftWithoutNextPass(String stepId, List<StepExecution> executions) {
        StepExecution last = null;
        for (var execution : executions) {
            if (execution.getParentExecutionId() != null || !Objects.equals(stepId, execution.getStepId())) {
                continue;
            }
            if (!execution.isSuperseded()) {
                return null;
            }
            if (last == null || execution.getIteration() > last.getIteration()) {
                last = execution;
            }
        }
        return last == null || StepExecution.LOOP_DISCARDED.equals(last.getLoopDecision()) ? null : last;
    }

    private StepExecutions() {
    }
}
