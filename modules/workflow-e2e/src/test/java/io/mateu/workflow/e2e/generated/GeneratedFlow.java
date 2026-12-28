package io.mateu.workflow.e2e.generated;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * A small definition as a tree of blocks, so that every one generated is well formed (each FORK has its JOIN, each
 * CHOICE its XOR JOIN, each LOCK encloses a block) and stays so when a block is taken out to reduce a failure.
 */
final class GeneratedFlow {

    enum Kind { ACTION, EACH, CHILD, EACH_CHILD, TIMER, MESSAGE, PAR, CHOICE, LOCK, OVERLAP, GROUP }

    /** A block. {@code n} names its steps; the options that do not apply to its kind are ignored. */
    static final class Node {
        final Kind kind;
        final int n;
        List<List<Node>> bodies = new ArrayList<>();
        int retries;
        boolean compensable;
        long timeout;
        int items;
        boolean sequential;
        int maxConcurrency;
        String onFailure = "failFast";
        String lock;
        String lock2;
        boolean unlock = true;
        int child;
        boolean shared;

        Node(Kind kind, int n) {
            this.kind = kind;
            this.n = n;
        }

        Node copy() {
            var c = new Node(kind, n);
            c.retries = retries;
            c.compensable = compensable;
            c.timeout = timeout;
            c.items = items;
            c.sequential = sequential;
            c.maxConcurrency = maxConcurrency;
            c.onFailure = onFailure;
            c.lock = lock;
            c.lock2 = lock2;
            c.unlock = unlock;
            c.child = child;
            c.shared = shared;
            for (var body : bodies) {
                c.bodies.add(copyOf(body));
            }
            return c;
        }

        String id() {
            return switch (kind) {
                case ACTION -> "a";
                case EACH -> "each";
                case CHILD -> "child";
                case EACH_CHILD -> "kids";
                case TIMER -> "timer";
                case MESSAGE -> "msg";
                case PAR -> "fork";
                case CHOICE -> "choice";
                case LOCK, OVERLAP -> "lock";
                case GROUP -> "g";
            } + n;
        }
    }

    static List<Node> copyOf(List<Node> nodes) {
        var copy = new ArrayList<Node>();
        nodes.forEach(node -> copy.add(node.copy()));
        return copy;
    }

    List<Node> body = new ArrayList<>();
    /** null, or a processLock: its name. */
    String processLock;
    boolean holdOnError;
    /** The flow may end in an END that rolls it back. */
    boolean undoEnd;

    GeneratedFlow copy() {
        var c = new GeneratedFlow();
        c.body = copyOf(body);
        c.processLock = processLock;
        c.holdOnError = holdOnError;
        c.undoEnd = undoEnd;
        return c;
    }

    private static void each(List<Node> nodes, boolean inside, java.util.function.BiConsumer<Node, Boolean> visitor) {
        for (var node : nodes) {
            visitor.accept(node, inside);
            boolean section = inside || node.kind == Kind.LOCK || node.kind == Kind.OVERLAP;
            node.bodies.forEach(body -> each(body, section, visitor));
        }
    }

    private boolean any(java.util.function.BiPredicate<Node, Boolean> what) {
        var found = new boolean[1];
        each(body, false, (node, inside) -> found[0] |= what.test(node, inside));
        return found[0];
    }

    private static boolean isAChild(Node node) {
        return node.kind == Kind.CHILD || node.kind == Kind.EACH_CHILD;
    }

    boolean startsChildren() {
        return any((node, inside) -> isAChild(node));
    }

    boolean starts(int kid) {
        return any((node, inside) -> isAChild(node) && node.child == kid);
    }

    /**
     * With every section closed by its UNLOCK, so that none goes on to where the child is: a group that fails leaves
     * the UNLOCK it has inside undone, and the lock is kept to the end.
     */
    boolean startsOutsideItsSections(int kid) {
        return !any((node, inside) -> isAChild(node) && node.child == kid && inside || node.kind == Kind.LOCK && !node.unlock
                || node.kind == Kind.GROUP && takesALock(node)) && !comesBeforeALock(body, kid);
    }

    /** Run again from the child on, a process keeps the lock it has further on: the child would wait for it. */
    private static boolean comesBeforeALock(List<Node> nodes, int kid) {
        boolean seen = false;
        for (var node : nodes) {
            if (seen && takesALock(node) || node.bodies.stream().anyMatch(body -> comesBeforeALock(body, kid))) {
                return true;
            }
            seen |= startsTheChild(node, kid);
        }
        return false;
    }

    private static boolean startsTheChild(Node node, int kid) {
        return isAChild(node) && node.child == kid
                || node.bodies.stream().flatMap(List::stream).anyMatch(inner -> startsTheChild(inner, kid));
    }

    private static boolean takesALock(Node node) {
        return node.lock != null || node.bodies.stream().flatMap(List::stream).anyMatch(GeneratedFlow::takesALock);
    }

    Set<String> locks() {
        var locks = new TreeSet<String>();
        each(body, false, (node, inside) -> {
            if (node.lock != null) {
                locks.add(node.lock);
            }
            if (node.lock2 != null) {
                locks.add(node.lock2);
            }
        });
        return locks;
    }

    static final List<String> LOCKS = List.of("ops", "hotel", "room");

    // ── what the model knows of the definition, worked out from the tree ──

    /** A step as the model sees it. */
    record StepInfo(String id, String type, List<String> after, boolean any, Set<String> inside, String group,
                    String undoneBy, Node node) {
    }

    final Map<String, StepInfo> steps = new LinkedHashMap<>();
    /** Compensation step → the steps it undoes. */
    final Map<String, Set<String>> undoes = new LinkedHashMap<>();
    /** Group → the step its failure goes on at. */
    final Map<String, String> routes = new LinkedHashMap<>();
    /** LOCK step → lock name; UNLOCK step → lock name. */
    final Map<String, String> lockSteps = new LinkedHashMap<>();
    final Map<String, String> unlockSteps = new LinkedHashMap<>();
    final Set<Integer> choices = new TreeSet<>();
    private final StringBuilder yaml = new StringBuilder();
    private final StringBuilder groups = new StringBuilder();
    private String prefix;

    private record At(String step, String guard) {
    }

    /** The definition's YAML; fills in what the model knows. */
    String render(String id, String kidPrefix) {
        steps.clear();
        undoes.clear();
        routes.clear();
        lockSteps.clear();
        unlockSteps.clear();
        choices.clear();
        yaml.setLength(0);
        groups.setLength(0);
        prefix = kidPrefix;
        step("start", "START", "", List.of(), false, Set.of(), null, null, null);
        var last = emit(body, new At("start", null), new LinkedHashSet<>(), null);
        if (undoEnd) {
            step("undo", "CHOICE", "", List.of(last), false, Set.of(), null, null, null);
            step("undone", "END", ", compensate: true", List.of(new At("undo", "undo == 'yes'")), true, Set.of(), null, null, null);
            last = new At("undo", null);
        }
        step("end", "END", "", List.of(last), true, Set.of(), null, null, null);
        for (var undo : undoes.keySet()) {
            step(undo, "ACTION", ", topic: w, retries: 1", List.of(), false, Set.of(), null, null, null);
        }
        var head = "id: " + id + "\nname: " + id + "\nversion: 1\n";
        if (processLock != null) {
            head += "processLock: { name: " + processLock + ", key: bookingId" + (holdOnError ? ", holdOnError: true" : "") + " }\n";
        }
        if (!groups.isEmpty()) {
            head += "groups:\n" + groups;
        }
        return head + "steps:\n" + yaml;
    }

    private void step(String id, String type, String more, List<At> after, boolean any, Set<String> inside, String group,
                      String undoneBy, Node node) {
        steps.put(id, new StepInfo(id, type, after.stream().map(At::step).toList(), any, Set.copyOf(inside), group, undoneBy, node));
        yaml.append("  - { id: ").append(id).append(", type: ").append(type).append(", name: ").append(id).append(more);
        if (group != null) {
            yaml.append(", group: ").append(group);
        }
        if (undoneBy != null) {
            yaml.append(", compensable: true, compensationStepId: ").append(undoneBy);
        }
        if (!after.isEmpty()) {
            yaml.append(", preconditions: [");
            var separator = "";
            for (var at : after) {
                yaml.append(separator).append("{ stepId: ").append(at.step());
                if (at.guard() != null) {
                    yaml.append(", expression: \"").append(at.guard()).append('"');
                }
                yaml.append(" }");
                separator = ", ";
            }
            yaml.append(']');
        }
        yaml.append(" }\n");
    }

    private At emit(List<Node> nodes, At at, Set<String> inside, String group) {
        for (var node : nodes) {
            at = emit(node, at, inside, group);
        }
        return at;
    }

    private String undoOf(Node node) {
        if (!node.compensable) {
            return null;
        }
        var undo = node.shared ? "undo-shared" : "undo-" + node.id();
        undoes.computeIfAbsent(undo, k -> new LinkedHashSet<>()).add(node.id());
        return undo;
    }

    /** {@code inside} is changed by a LOCK that is never released: what follows is in its section. */
    private At emit(Node node, At at, Set<String> inside, String group) {
        var id = node.id();
        switch (node.kind) {
            case ACTION -> step(id, "ACTION", ", topic: w, retries: " + node.retries + (node.timeout > 0 ? ", timeout: PT"
                    + node.timeout + "S" : ""), List.of(at), false, inside, group, undoOf(node), node);
            case EACH -> step(id, "ACTION", ", topic: w, retries: " + node.retries + forEach(node), List.of(at), false, inside,
                    group, undoOf(node), node);
            case CHILD -> step(id, "PROCESS", ", childWorkflowDefinitionId: " + prefix + node.child + ", outputVariables: [ref], retries: "
                    + node.retries, List.of(at), false, inside, group, undoOf(node), node);
            case EACH_CHILD -> step(id, "PROCESS", ", childWorkflowDefinitionId: " + prefix + node.child + ", outputVariables: [ref], retries: "
                    + node.retries + forEach(node), List.of(at), false, inside, group, undoOf(node), node);
            case TIMER -> step(id, "TIMER", ", duration: PT60S", List.of(at), false, inside, group, null, node);
            case MESSAGE -> step(id, "WAIT_FOR_MESSAGE", ", messageName: m" + node.n + ", correlationExpression: businessKey",
                    List.of(at), false, inside, group, null, node);
            case PAR -> {
                step(id, "FORK", "", List.of(at), false, inside, group, null, node);
                var ends = new ArrayList<At>();
                var after = new LinkedHashSet<>(inside);
                for (var body : node.bodies) {
                    var branch = new LinkedHashSet<>(inside);
                    ends.add(emit(body, new At(id, null), branch, group));
                    after.addAll(branch);
                }
                inside.addAll(after);
                step("join" + node.n, "JOIN", ", joinType: AND", ends, false, inside, group, null, node);
                return new At("join" + node.n, null);
            }
            case CHOICE -> {
                choices.add(node.n);
                step(id, "CHOICE", "", List.of(at), false, inside, group, null, node);
                var ends = new ArrayList<At>();
                Set<String> both = null;
                for (int i = 0; i < node.bodies.size(); i++) {
                    var branch = new LinkedHashSet<>(inside);
                    ends.add(emit(node.bodies.get(i), new At(id, i == 0 ? "pick" + node.n + " == 'x'" : null), branch, group));
                    if (both == null) {
                        both = branch;
                    } else {
                        both.retainAll(branch);
                    }
                }
                inside.addAll(both);
                step("xor" + node.n, "JOIN", ", joinType: XOR", ends, true, inside, group, null, node);
                return new At("xor" + node.n, null);
            }
            case LOCK -> {
                step(id, "LOCK", ", lockName: " + node.lock + ", lockKey: bookingId", List.of(at), false, inside, group, null, node);
                lockSteps.put(id, node.lock);
                inside.add(node.lock);
                var last = emit(node.bodies.get(0), new At(id, null), inside, group);
                if (!node.unlock) {
                    return last;
                }
                inside.remove(node.lock);
                step("un" + id, "UNLOCK", ", lockName: " + node.lock + ", lockKey: bookingId", List.of(last), false, inside, group, null, node);
                unlockSteps.put("un" + id, node.lock);
                return new At("un" + id, null);
            }
            case OVERLAP -> {
                var second = id + "b";
                step(id, "LOCK", ", lockName: " + node.lock + ", lockKey: bookingId", List.of(at), false, inside, group, null, node);
                lockSteps.put(id, node.lock);
                inside.add(node.lock);
                step(second, "LOCK", ", lockName: " + node.lock2 + ", lockKey: bookingId", List.of(new At(id, null)), false, inside, group, null, node);
                lockSteps.put(second, node.lock2);
                inside.add(node.lock2);
                var last = emit(node.bodies.get(0), new At(second, null), inside, group);
                inside.remove(node.lock);
                step("un" + id, "UNLOCK", ", lockName: " + node.lock + ", lockKey: bookingId", List.of(last), false, inside, group, null, node);
                unlockSteps.put("un" + id, node.lock);
                last = emit(node.bodies.get(1), new At("un" + id, null), inside, group);
                inside.remove(node.lock2);
                step("un" + second, "UNLOCK", ", lockName: " + node.lock2 + ", lockKey: bookingId", List.of(last), false, inside, group, null, node);
                unlockSteps.put("un" + second, node.lock2);
                return new At("un" + second, null);
            }
            case GROUP -> {
                var alt = "alt" + node.n;
                groups.append("  - { id: ").append(id).append(", name: ").append(id).append(", onError: ").append(alt)
                        .append(node.timeout > 0 ? ", timeout: PT" + node.timeout + "S" : "").append(" }\n");
                routes.put(id, alt);
                var before = Set.copyOf(inside);
                var last = emit(node.bodies.get(0), at, inside, id);
                inside.retainAll(before);
                step(alt, "ACTION", ", topic: w, retries: 1", List.of(), false, inside, null, null, node);
                step("xor" + node.n, "JOIN", ", joinType: XOR", List.of(last, new At(alt, null)), true, inside, null, null, node);
                return new At("xor" + node.n, null);
            }
        }
        return new At(id, null);
    }

    private static String forEach(Node node) {
        return ", forEach: { items: \"" + List.of("[]", "['A']", "['A', 'B']", "['A', 'B', 'C']").get(node.items)
                + "\", as: item" + (node.sequential ? ", mode: sequential" : "")
                + (node.maxConcurrency > 0 ? ", maxConcurrency: " + node.maxConcurrency : "")
                + ", onIterationFailure: " + node.onFailure + " }";
    }

    /** The step and everything after it; with {@code retake}, what a busy lock can move the point back to. */
    Set<String> downstream(String from) {
        var all = new LinkedHashSet<String>();
        all.add(from);
        for (boolean more = true; more; ) {
            more = false;
            for (var step : steps.values()) {
                if (step.after().stream().anyMatch(all::contains)) {
                    more |= all.add(step.id());
                }
            }
        }
        return all;
    }
}
