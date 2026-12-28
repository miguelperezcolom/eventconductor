package io.mateu.workflow.e2e.generated;

import java.util.ArrayList;
import java.util.List;

/** Makes a case that fails as small as it can while it still fails in the same way. */
final class CaseReducer {

    private CaseReducer() {
    }

    static boolean fails(EngineAtWork node, GeneratedCase c, String kind) {
        var problems = new CasePlayer(node, c).play();
        if (!problems.isEmpty() && !node.store.equals("memory")) {
            node.fresh();
        }
        return problems.stream().anyMatch(problem -> problem.kind().equals(kind));
    }

    /** Takes out what the failure does not need: actions, processes, blocks, options. */
    static GeneratedCase reduce(EngineAtWork node, GeneratedCase c, String kind) {
        int tries = 0;
        for (boolean smaller = true; smaller && tries < 1500; ) {
            smaller = false;
            for (var candidate : simpler(c)) {
                if (++tries % 200 == 0) {
                    node.fresh();
                }
                try {
                    if (fails(node, candidate, kind)) {
                        c = candidate;
                        smaller = true;
                        break;
                    }
                } catch (RuntimeException notAFlow) {
                    // a definition that is refused
                }
            }
        }
        return c;
    }

    private static List<GeneratedCase> simpler(GeneratedCase c) {
        var all = new ArrayList<GeneratedCase>();
        for (int size = c.acts.size() / 2; size >= 1; size /= 2) {
            for (int from = 0; from + size <= c.acts.size(); from += size) {
                var copy = c.copy();
                copy.acts.subList(from, from + size).clear();
                all.add(copy);
            }
        }
        for (int i = 0; i < c.starts.size() && c.starts.size() > 1; i++) {
            var copy = c.copy();
            copy.starts.remove(i);
            all.add(copy);
        }
        if (c.inline > 0) {
            var copy = c.copy();
            copy.inline = 0;
            all.add(copy);
        }
        for (int f = 0; f < c.flows.size() + c.kids.size(); f++) {
            int flow = f;
            int blocks = count(flowOf(c, f).body);
            for (int b = 0; b < blocks; b++) {
                int block = b;
                for (int how = 0; how < 3; how++) {
                    var copy = c.copy();
                    if (change(flowOf(copy, flow).body, new int[]{block}, how, true)) {
                        all.add(copy);
                    }
                }
                for (int option = 0; option < 8; option++) {
                    var copy = c.copy();
                    if (plain(nodeAt(flowOf(copy, flow).body, new int[]{block}), option)) {
                        all.add(copy);
                    }
                }
            }
            if (flowOf(c, f).processLock != null) {
                var copy = c.copy();
                flowOf(copy, f).processLock = null;
                all.add(copy);
                if (flowOf(c, f).holdOnError) {
                    copy = c.copy();
                    flowOf(copy, f).holdOnError = false;
                    all.add(copy);
                }
            }
            if (flowOf(c, f).undoEnd) {
                var copy = c.copy();
                flowOf(copy, f).undoEnd = false;
                all.add(copy);
            }
        }
        return all;
    }

    private static GeneratedFlow flowOf(GeneratedCase c, int i) {
        return i < c.flows.size() ? c.flows.get(i) : c.kids.get(i - c.flows.size());
    }

    private static int count(List<GeneratedFlow.Node> nodes) {
        return nodes.stream().mapToInt(node -> 1 + node.bodies.stream().mapToInt(CaseReducer::count).sum()).sum();
    }

    private static GeneratedFlow.Node nodeAt(List<GeneratedFlow.Node> nodes, int[] index) {
        for (var node : nodes) {
            if (index[0]-- == 0) {
                return node;
            }
            for (var body : node.bodies) {
                var found = nodeAt(body, index);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** 0: without the block; 1: what is inside, without it; 2: a plain step in its place. */
    private static boolean change(List<GeneratedFlow.Node> nodes, int[] index, int how, boolean top) {
        for (int i = 0; i < nodes.size(); i++) {
            var node = nodes.get(i);
            if (index[0]-- == 0) {
                switch (how) {
                    case 0 -> {
                        if (nodes.size() == 1) {
                            return false;
                        }
                        nodes.remove(i);
                    }
                    case 1 -> {
                        if (node.bodies.isEmpty()) {
                            return false;
                        }
                        nodes.remove(i);
                        for (var body : node.bodies) {
                            nodes.addAll(i, body);
                        }
                    }
                    default -> {
                        if (node.kind == GeneratedFlow.Kind.ACTION) {
                            return false;
                        }
                        nodes.set(i, new GeneratedFlow.Node(GeneratedFlow.Kind.ACTION, node.n));
                    }
                }
                return true;
            }
            for (var body : node.bodies) {
                if (change(body, index, how, false)) {
                    return true;
                }
                if (index[0] < 0) {
                    return false;
                }
            }
        }
        return false;
    }

    private static boolean plain(GeneratedFlow.Node node, int option) {
        switch (option) {
            case 0 -> { if (node.retries == 0) return false; node.retries = 0; }
            case 1 -> { if (!node.compensable) return false; node.compensable = false; }
            case 2 -> { if (node.timeout == 0) return false; node.timeout = 0; }
            case 3 -> { if (node.items < 2) return false; node.items--; }
            case 4 -> { if (!node.sequential && node.maxConcurrency == 0) return false; node.sequential = false; node.maxConcurrency = 0; }
            case 5 -> { if (node.onFailure.equals("failFast")) return false; node.onFailure = "failFast"; }
            case 6 -> { if (!node.shared) return false; node.shared = false; }
            default -> { if (node.unlock) return false; node.unlock = true; }
        }
        return true;
    }
}
