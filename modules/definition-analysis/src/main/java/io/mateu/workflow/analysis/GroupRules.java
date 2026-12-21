package io.mateu.workflow.analysis;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The rules of step groups (top-level {@code groups}, a step's {@code group}) and of compensation fallbacks
 * (a compensation step's {@code onErrorStepId}), on their generic form, shared as code by the engine and
 * the Maven plugin.
 *
 * <p>A group recovers by compensating its own completed steps and routing on outside it, so: its routes
 * are steps outside it, a compensation (or a fallback) is never a member — the recovery runs those, the
 * flow does not — and no loop re-runs part of a group (its clock and its failure are once per process).
 * A fallback is reached only through its compensation, so it has no preconditions of its own.
 */
public final class GroupRules {

    /** Step types that may not be in a group: the entry and the exits of the flow. */
    private static final Set<String> NOT_IN_A_GROUP = Set.of("START", "END", "CONTINUE_AS_NEW");

    /** A declared group. */
    public record Group(String id, String onError, String onTimeout) {
    }

    /**
     * One step as far as these rules care.
     *
     * @param id                 the step id
     * @param type               the step type name
     * @param group              the group it names, or null
     * @param preconditions      the ids of the steps it waits for, whichever way they were declared
     * @param compensationStepId the step that undoes it, or null
     * @param onErrorStepId      its fallback, if it is a compensation, or null
     * @param loopBackTo         the target of its {@code loopBack}, or null
     */
    public record Node(String id, String type, String group, List<String> preconditions, String compensationStepId,
                       String onErrorStepId, String loopBackTo) {
        public Node {
            preconditions = preconditions == null ? List.of() : List.copyOf(preconditions);
        }
    }

    private GroupRules() {
    }

    /** What is wrong with the groups and fallbacks of a definition; empty when nothing is. */
    public static List<String> check(Collection<Group> declared, Collection<Node> input) {
        var errors = new ArrayList<String>();
        var nodes = new LinkedHashMap<String, Node>();
        for (var node : input) {
            if (node != null && node.id() != null) {
                nodes.put(node.id(), node);
            }
        }
        var groups = new LinkedHashMap<String, Group>();
        for (var group : declared == null ? List.<Group>of() : declared) {
            if (group == null || isBlank(group.id())) {
                errors.add("A group must have an id.");
                continue;
            }
            if (groups.putIfAbsent(group.id(), group) != null) {
                errors.add("Group '" + group.id() + "' is declared twice.");
            }
        }
        var compensations = new HashSet<String>();
        var fallbacks = new HashSet<String>();
        for (var node : nodes.values()) {
            if (!isBlank(node.compensationStepId())) {
                compensations.add(node.compensationStepId());
            }
        }
        for (var node : nodes.values()) {
            if (!isBlank(node.onErrorStepId())) {
                fallbacks.add(node.onErrorStepId());
            }
        }

        // Members.
        var members = new HashMap<String, List<String>>();
        for (var node : nodes.values()) {
            if (isBlank(node.group())) {
                continue;
            }
            var where = "Step '" + node.id() + "'";
            if (!groups.containsKey(node.group())) {
                errors.add(where + " names group '" + node.group() + "', which the definition does not declare in groups.");
                continue;
            }
            if (node.type() != null && NOT_IN_A_GROUP.contains(node.type())) {
                errors.add(where + " is a " + node.type() + ", which cannot be in a group.");
            }
            if (compensations.contains(node.id())) {
                errors.add(where + " is a compensation, which cannot be in a group: the group's recovery runs it.");
            }
            if (fallbacks.contains(node.id())) {
                errors.add(where + " is the fallback of a compensation, which cannot be in a group.");
            }
            members.computeIfAbsent(node.group(), k -> new ArrayList<>()).add(node.id());
        }

        // Groups.
        for (var group : groups.values()) {
            var where = "Group '" + group.id() + "'";
            var of = members.getOrDefault(group.id(), List.of());
            if (of.isEmpty()) {
                errors.add(where + " has no steps: name it in the group of at least one step.");
            }
            for (var route : routes(group)) {
                var target = nodes.get(route.getValue());
                if (target == null) {
                    errors.add(where + "'s " + route.getKey() + " names step '" + route.getValue() + "', which does not exist.");
                } else if (Objects.equals(group.id(), target.group())) {
                    errors.add(where + "'s " + route.getKey() + " is step '" + route.getValue()
                            + "', which is in the group: the flow goes on outside it once the group failed.");
                } else if (compensations.contains(target.id())) {
                    errors.add(where + "'s " + route.getKey() + " is step '" + route.getValue() + "', a compensation.");
                } else if ("START".equals(target.type())
                        || !of.isEmpty() && of.stream().allMatch(member -> waitsFor(member, target.id(), nodes))) {
                    errors.add(where + "'s " + route.getKey() + " is step '" + route.getValue()
                            + "', which has already run when the group fails, so nothing would handle the failure.");
                }
            }
        }

        // No group routes, directly or through others, into a group that routed to it: once that one has
        // failed its steps are cancelled, and the failure would go nowhere.
        var routesTo = new LinkedHashMap<String, java.util.Set<String>>();
        for (var group : groups.values()) {
            for (var route : routes(group)) {
                var target = nodes.get(route.getValue());
                if (target != null && !isBlank(target.group()) && groups.containsKey(target.group())
                        && !Objects.equals(group.id(), target.group())) {
                    routesTo.computeIfAbsent(group.id(), k -> new java.util.LinkedHashSet<>()).add(target.group());
                }
            }
        }
        var reported = new java.util.HashSet<java.util.Set<String>>();
        for (var start : routesTo.keySet()) {
            var cycle = cycleFrom(start, routesTo);
            if (cycle != null && reported.add(new java.util.HashSet<>(cycle))) {
                errors.add("Groups " + cycle + " route into each other: a group would route to a step of a group that"
                        + " has already failed, whose steps are cancelled, so nothing would handle the failure.");
            }
        }

        // No loop re-runs part of a group.
        if (!members.isEmpty()) {
            var loopNodes = nodes.values().stream()
                    .map(n -> new LoopRules.Node(n.id(), n.type(), n.preconditions(), n.compensationStepId(), null, null, null))
                    .toList();
            var successors = LoopRules.successorsOf(loopNodes);
            for (var node : nodes.values()) {
                if (isBlank(node.loopBackTo())) {
                    continue;
                }
                var section = LoopRules.section(node.loopBackTo(), node.id(), successors, nodes);
                for (var stepId : section) {
                    var member = nodes.get(stepId);
                    if (member != null && !isBlank(member.group())) {
                        errors.add("Step '" + node.id() + "' loops back over step '" + stepId + "' of group '"
                                + member.group() + "': a loop may not re-run part of a group.");
                        break;
                    }
                }
            }
        }

        // Compensation fallbacks.
        for (var node : nodes.values()) {
            if (isBlank(node.onErrorStepId())) {
                continue;
            }
            var where = "Step '" + node.id() + "'";
            if (!compensations.contains(node.id())) {
                errors.add(where + " declares onErrorStepId, which only a compensation step may: name it in some step's compensationStepId.");
            }
            var fallback = nodes.get(node.onErrorStepId());
            if (fallback == null) {
                errors.add(where + "'s onErrorStepId names step '" + node.onErrorStepId() + "', which does not exist.");
                continue;
            }
            if (fallback.id().equals(node.id())) {
                errors.add(where + " names itself as its onErrorStepId.");
            } else if (compensations.contains(fallback.id())) {
                errors.add(where + "'s onErrorStepId is step '" + fallback.id() + "', a compensation.");
            }
            if (!fallback.preconditions().isEmpty()) {
                errors.add("Step '" + fallback.id() + "' is the onErrorStepId of '" + node.id()
                        + "' and has preconditions: a fallback is reached only when its compensation fails.");
            }
        }
        return errors;
    }

    private static List<Map.Entry<String, String>> routes(Group group) {
        var routes = new ArrayList<Map.Entry<String, String>>();
        if (!isBlank(group.onError())) routes.add(Map.entry("onError", group.onError()));
        if (!isBlank(group.onTimeout())) routes.add(Map.entry("onTimeout", group.onTimeout()));
        return routes;
    }

    /** The groups of a route cycle through {@code start}, in route order; null when there is none. */
    private static List<String> cycleFrom(String start, Map<String, java.util.Set<String>> routesTo) {
        var path = new ArrayList<String>();
        return walk(start, start, routesTo, path, new java.util.HashSet<>()) ? path : null;
    }

    private static boolean walk(String current, String start, Map<String, java.util.Set<String>> routesTo,
                                List<String> path, java.util.Set<String> seen) {
        path.add(current);
        for (var next : routesTo.getOrDefault(current, java.util.Set.of())) {
            if (next.equals(start) || seen.add(next) && walk(next, start, routesTo, path, seen)) {
                return true;
            }
        }
        path.removeLast();
        return false;
    }

    /** Whether the step waits, directly or not, for {@code target}. */
    private static boolean waitsFor(String stepId, String target, Map<String, Node> nodes) {
        var seen = new java.util.HashSet<String>();
        var pending = new java.util.ArrayDeque<>(List.of(stepId));
        while (!pending.isEmpty()) {
            var node = nodes.get(pending.poll());
            if (node == null || !seen.add(node.id())) {
                continue;
            }
            if (node.preconditions().contains(target)) {
                return true;
            }
            pending.addAll(node.preconditions());
        }
        return false;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
