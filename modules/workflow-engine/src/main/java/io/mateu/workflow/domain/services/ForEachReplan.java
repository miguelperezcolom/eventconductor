package io.mateu.workflow.domain.services;

import io.mateu.workflow.domain.aggregates.ForEach;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Re-plans a running forEach whose items carry a key ({@code forEach.itemKey}) — an update's {@code replan}: the
 * items are read again from the process as it is now and compared with the iterations by key.
 *
 * <ul>
 *   <li><b>Kept</b> (same key): the iteration stays, whatever it is doing, with its item, position and label
 *       refreshed; a started one whose {@code until}/{@code deadline} reads the item has it re-rendered.</li>
 *   <li><b>Removed</b> (key no longer there): an iteration not finished is cancelled (a worker is sent the
 *       cancellation, a PROCESS iteration's child is cancelled as for any cancelled step); a finished one stays
 *       as it ended. Either way it no longer counts towards the step: it is set aside (superseded).</li>
 *   <li><b>Added</b> (new key): a new iteration, CREATED; the orchestrator starts it within the concurrency.</li>
 * </ul>
 *
 * The step's total becomes the number of items, so it completes when the iterations of the items it has now
 * have. Pure: it changes the executions it is given and returns them; the caller saves them.
 */
public final class ForEachReplan {

    /** Why a re-plan could not be made; nothing was changed. */
    public static final class ReplanException extends RuntimeException {
        public ReplanException(String message) {
            super(message);
        }
    }

    /**
     * What a re-plan did.
     *
     * @param changed   the executions to save (the container, kept, removed and new iterations)
     * @param kept      keys kept
     * @param removed   keys removed
     * @param added     keys added
     * @param refreshed keys whose item changed
     * @param children  for each kept PROCESS iteration whose item changed: its id → the variables its child is given
     *                  again (its {@code input} rendered for the new item, or the item and index without one)
     * @param stopped   the iterations of removed items that were in flight and are now cancelled (a PROCESS
     *                  iteration's child is then rolled back by the caller)
     */
    public record Result(List<StepExecution> changed, List<String> kept, List<String> removed, List<String> added,
                         List<String> refreshed, Map<String, List<io.mateu.workflow.domain.aggregates.Variable>> children,
                         List<StepExecution> stopped) {

        public static final Result NOTHING = new Result(List.of(), List.of(), List.of(), List.of(), List.of(), Map.of(),
                List.of());

        public String describe() {
            return "kept " + kept.size() + (refreshed.isEmpty() ? "" : " (" + refreshed.size() + " changed)")
                    + ", removed " + removed + ", added " + added;
        }
    }

    /**
     * Re-plans {@code container} (the forEach execution of {@code step}) against {@code process}. Nothing to do —
     * {@link Result#NOTHING} — when the step is not running (not started yet: it reads its items when it starts;
     * finished: left as it ended).
     *
     * @throws ReplanException when the items cannot be read, are too many, or two share a key
     */
    public static Result replan(StepExecution container, Step step, List<StepExecution> executions, Process process,
                                int maxItems) {
        var forEach = step.forEach();
        if (forEach == null || !forEach.keyed() || container == null
                || container.getStatus() != StepExecutionStatus.PENDING || container.totalIterations() < 0
                || container.compensatedStepId() != null) {
            return Result.NOTHING;
        }
        List<Object> items;
        try {
            items = MultiInstance.items(forEach, process);
        } catch (MultiInstance.ItemsException e) {
            throw new ReplanException("Step " + step.id() + ": " + e.getMessage());
        }
        if (items.size() > maxItems) {
            throw new ReplanException("Step " + step.id() + ": forEach items gave " + items.size()
                    + " elements, over the limit of " + maxItems + " (workflow.foreach.max-items).");
        }
        // The new plan, by key, in item order.
        var planned = new LinkedHashMap<String, Map<String, String>>();
        for (int i = 0; i < items.size(); i++) {
            var scope = MultiInstance.scopeFor(forEach, items.get(i), i);
            String key;
            try {
                key = MultiInstance.key(forEach, process, scope);
            } catch (MultiInstance.ItemsException e) {
                throw new ReplanException("Step " + step.id() + ": " + e.getMessage());
            }
            if (planned.put(key, scope) != null) {
                throw new ReplanException("Step " + step.id() + ": two items have the key '" + key
                        + "' (forEach itemKey '" + forEach.itemKey() + "'); keys must be unique.");
            }
        }
        // The iterations in force, by the key of the item they hold.
        var current = new LinkedHashMap<String, StepExecution>();
        for (var iteration : StepExecutions.iterationsOf(container, executions)) {
            String key;
            try {
                key = MultiInstance.key(forEach, process, iteration.scope());
            } catch (MultiInstance.ItemsException e) {
                throw new ReplanException("Step " + step.id() + ": the key of " + iteration.iterationName()
                        + " cannot be read: " + e.getMessage());
            }
            // An iteration a retry replaced is superseded already; of two live ones with one key (cannot happen
            // through a re-plan) the later wins.
            current.put(key, iteration);
        }
        var changed = new ArrayList<StepExecution>();
        var kept = new ArrayList<String>();
        var removed = new ArrayList<String>();
        var added = new ArrayList<String>();
        var refreshed = new ArrayList<String>();
        var children = new LinkedHashMap<String, List<io.mateu.workflow.domain.aggregates.Variable>>();
        var seen = new HashSet<String>();
        var stopped = new ArrayList<StepExecution>();
        int index = 0;
        for (var entry : planned.entrySet()) {
            var key = entry.getKey();
            // The scope as the item now sits, at its new position.
            var scope = MultiInstance.scopeFor(forEach, MultiInstance.structured(entry.getValue().get(forEach.itemVariable())), index);
            var label = label(container, forEach, process, scope, index);
            var iteration = current.get(key);
            if (iteration != null) {
                seen.add(key);
                kept.add(key);
                if (iteration.rescope(index, scope, label, process)) {
                    refreshed.add(key);
                    if (io.mateu.workflow.domain.aggregates.StepType.PROCESS.equals(step.type())
                            && iteration.getStatus().keepsTheProcessInFlight()) {
                        children.put(iteration.getId(), childVariables(step, process, iteration.getId(), scope));
                    }
                }
                changed.add(iteration);
            } else {
                added.add(key);
                changed.add(StepExecution.iterationOf(container, container.getStepJson(), index, scope, label));
            }
            index++;
        }
        for (var entry : current.entrySet()) {
            if (seen.contains(entry.getKey())) {
                continue;
            }
            var iteration = entry.getValue();
            removed.add(entry.getKey());
            var status = iteration.getStatus();
            if (status == StepExecutionStatus.CREATED) {
                iteration.cancelQuietly();
            } else if (status.keepsTheProcessInFlight()) {
                iteration.updateStatus(StepExecutionStatus.CANCELLED);
                stopped.add(iteration);
            }
            iteration.supersede(null);
            changed.add(iteration);
        }
        container.replanned(planned.size(), "forEach on step " + step.id() + " re-planned: kept " + kept.size()
                + (refreshed.isEmpty() ? "" : " (" + refreshed.size() + " with a changed item)")
                + ", removed " + removed.size() + (removed.isEmpty() ? "" : " " + removed)
                + ", added " + added.size() + (added.isEmpty() ? "" : " " + added) + ".");
        changed.add(container);
        return new Result(changed, kept, removed, added, refreshed, children, stopped);
    }

    /** What the child of a PROCESS iteration is given again for its changed item. */
    private static List<io.mateu.workflow.domain.aggregates.Variable> childVariables(Step step, Process process,
                                                                                    String iterationId, Map<String, String> scope) {
        if (step.input() == null) {
            return scope.entrySet().stream()
                    .map(e -> new io.mateu.workflow.domain.aggregates.Variable(e.getKey(), e.getValue())).toList();
        }
        var seen = process.withVariables(MultiInstance.overlay(process.getVariables(), scope));
        try {
            return StepIoMapping.input(step, seen, iterationId, MultiInstance.typed(scope), seen.getVariables());
        } catch (StepIoMapping.MappingException e) {
            throw new ReplanException("Step " + step.id() + ": the input of the changed item could not be rendered: "
                    + e.getMessage());
        }
    }

    private static String label(StepExecution container, ForEach forEach, Process process, Map<String, String> scope,
                                int index) {
        try {
            return MultiInstance.label(forEach, process, scope);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private ForEachReplan() {
    }
}
