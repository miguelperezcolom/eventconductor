package io.mateu.workflow.analysis;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/**
 * The rules of the steps another step names as a route the engine takes for it — its on-timeout branch
 * ({@code onTimeoutStepId}, a USER_TASK's {@code escalateTo}) and its {@code compensationStepId} — on their
 * generic form, shared as code by the engine and the Maven plugin.
 *
 * <p>A timed-out step with an on-timeout branch is <em>handled</em>: it does not fail the process, the flow
 * goes on at the branch. So the branch has to be a step that can still start at that moment — one that
 * exists, is not the step itself, is not the START and is not a step the timed-out one waited for (that one
 * has already run). Otherwise the timeout is swallowed: nothing runs, what waited for the step is cancelled
 * and the process ends COMPLETED.
 *
 * <p>A compensation is run by the rollback, so it is never the entry or an exit of the flow.
 */
public final class RouteRules {

    /** Step types that cannot undo another step: the entry and the exits of the flow. */
    private static final Set<String> NOT_A_COMPENSATION = Set.of("START", "END", "CONTINUE_AS_NEW");

    /**
     * One step as far as these rules care.
     *
     * @param id                 the step id
     * @param type               the step type name
     * @param preconditions      the ids of the steps it waits for, whichever way they were declared
     * @param onTimeoutStepId    its on-timeout branch, or null
     * @param escalateTos        the steps its escalations route to ({@code escalateTo}); empty when none
     * @param compensationStepId the step that undoes it, or null
     */
    public record Node(String id, String type, List<String> preconditions, String onTimeoutStepId,
                       List<String> escalateTos, String compensationStepId) {
        public Node {
            preconditions = preconditions == null ? List.of() : List.copyOf(preconditions);
            escalateTos = escalateTos == null ? List.of() : List.copyOf(escalateTos);
        }
    }

    private RouteRules() {
    }

    /** What is wrong with the on-timeout branches and compensations of a definition; empty when nothing is. */
    public static List<String> check(Collection<Node> input) {
        var errors = new ArrayList<String>();
        var nodes = new LinkedHashMap<String, Node>();
        for (var node : input) {
            if (node != null && node.id() != null) {
                nodes.putIfAbsent(node.id(), node);
            }
        }
        for (var node : nodes.values()) {
            var where = "Step '" + node.id() + "'";
            if (!isBlank(node.onTimeoutStepId())) {
                var target = nodes.get(node.onTimeoutStepId());
                if (target == null) {
                    errors.add(where + " references unknown on-timeout step '" + node.onTimeoutStepId() + "'.");
                } else if (target.id().equals(node.id())) {
                    errors.add(where + " cannot have itself as its on-timeout step.");
                } else {
                    timeoutRoute(node, target, "onTimeoutStepId", nodes, errors);
                }
            }
            for (var escalateTo : node.escalateTos()) {
                // That it exists and is another step is UserTaskRules' to say, with the escalation's index.
                var target = isBlank(escalateTo) ? null : nodes.get(escalateTo);
                if (target != null && !target.id().equals(node.id())) {
                    timeoutRoute(node, target, "escalateTo", nodes, errors);
                }
            }
            // That it exists and is another step is said where the preconditions are checked.
            var compensation = isBlank(node.compensationStepId()) ? null : nodes.get(node.compensationStepId());
            if (compensation != null && compensation.type() != null && NOT_A_COMPENSATION.contains(compensation.type())) {
                errors.add(where + "'s compensationStepId is step '" + compensation.id() + "', a "
                        + compensation.type() + ": the entry and the exits of the flow do not undo a step.");
            }
        }
        return errors;
    }

    private static void timeoutRoute(Node node, Node target, String field, LinkedHashMap<String, Node> nodes,
                                     List<String> errors) {
        var where = "Step '" + node.id() + "''s " + field + " is step '" + target.id() + "', ";
        if ("START".equals(target.type())) {
            errors.add(where + "the START: it has already run when '" + node.id()
                    + "' times out, so nothing would handle the timeout.");
        } else if (waitsFor(node, target.id(), nodes)) {
            errors.add(where + "which '" + node.id() + "' waits for: it has already run when '" + node.id()
                    + "' times out, so nothing would handle the timeout.");
        } else if (reachedOnlyThroughTheTimeoutOf(node, target, nodes)) {
            errors.add(where + "whose own timeout leads to '" + node.id() + "': it has already run when '"
                    + node.id() + "' times out, so nothing would handle the timeout.");
        }
    }

    /**
     * Whether {@code node} starts only once {@code target} has timed out: it waits for nothing, and every
     * on-timeout branch that leads to it starts at {@code target} or further along {@code target}'s own
     * branches. Its on-timeout branch back to {@code target} then closes a circle nothing can run twice.
     */
    private static boolean reachedOnlyThroughTheTimeoutOf(Node node, Node target, LinkedHashMap<String, Node> nodes) {
        if (!node.preconditions().isEmpty()) {
            return false;
        }
        var afterTarget = new HashSet<String>();
        var pending = new ArrayDeque<String>();
        pending.add(target.id());
        while (!pending.isEmpty()) {
            var current = nodes.get(pending.poll());
            if (current == null || !afterTarget.add(current.id())) {
                continue;
            }
            pending.addAll(routesOf(current));
        }
        if (!afterTarget.contains(node.id())) {
            return false;
        }
        for (var other : nodes.values()) {
            if (!other.id().equals(node.id()) && routesOf(other).contains(node.id()) && !afterTarget.contains(other.id())) {
                return false;
            }
        }
        return true;
    }

    private static List<String> routesOf(Node node) {
        var routes = new ArrayList<String>();
        if (!isBlank(node.onTimeoutStepId())) {
            routes.add(node.onTimeoutStepId());
        }
        for (var escalateTo : node.escalateTos()) {
            if (!isBlank(escalateTo)) {
                routes.add(escalateTo);
            }
        }
        return routes;
    }

    /** Whether {@code node} waits for {@code ancestorId}, directly or through other steps. */
    private static boolean waitsFor(Node node, String ancestorId, LinkedHashMap<String, Node> nodes) {
        var seen = new HashSet<String>();
        var pending = new ArrayDeque<>(node.preconditions());
        while (!pending.isEmpty()) {
            var id = pending.poll();
            if (id == null || !seen.add(id)) {
                continue;
            }
            if (id.equals(ancestorId)) {
                return true;
            }
            var precondition = nodes.get(id);
            if (precondition != null) {
                pending.addAll(precondition.preconditions());
            }
        }
        return false;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
