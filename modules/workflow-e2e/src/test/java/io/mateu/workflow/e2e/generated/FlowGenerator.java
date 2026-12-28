package io.mateu.workflow.e2e.generated;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Makes definitions up, always the same ones for the same {@link Random}. */
final class FlowGenerator {
    final Random r;
    final int kids;
    /** More children than anything else. */
    private final boolean family;
    int n;
    int budget;
    private int firstKid;

    FlowGenerator(Random r, int kids, boolean family) {
        this.family = family;
        this.r = r;
        this.kids = kids;
    }

    GeneratedFlow root() {
        firstKid = 0;
        var flow = new GeneratedFlow();
        budget = 2 + r.nextInt(6);
        if (r.nextInt(4) == 0) {
            flow.processLock = "whole";
            flow.holdOnError = r.nextInt(3) == 0;
        }
        flow.undoEnd = r.nextInt(6) == 0;
        flow.body = block(0, new int[]{0}, true, false, kids > 0);
        return flow;
    }

    /** A child may start the ones after it, never itself: the last one starts none. */
    GeneratedFlow kid(int index) {
        firstKid = index + 1;
        var flow = new GeneratedFlow();
        budget = 1 + r.nextInt(3);
        if (r.nextInt(5) == 0 && firstKid == kids) { // with children of its own, one could wait for the lock it has
            flow.processLock = "kid";
        }
        flow.undoEnd = r.nextInt(5) == 0;
        flow.body = block(1, new int[]{GeneratedFlow.LOCKS.size()}, false, false, firstKid < kids);
        return flow;
    }

    /**
     * {@code nextLock}: locks are only taken in one order, and on one branch of a FORK, or two processes would wait
     * for each other by the author's fault.
     */
    private List<GeneratedFlow.Node> block(int depth, int[] nextLock, boolean locks, boolean grouped, boolean children) {
        var nodes = new ArrayList<GeneratedFlow.Node>();
        int many = 1 + r.nextInt(depth == 0 ? 3 : 2);
        for (int i = 0; i < many && (budget > 0 || nodes.isEmpty()); i++) {
            nodes.add(node(depth, nextLock, locks, grouped, children));
        }
        return nodes;
    }

    private GeneratedFlow.Node node(int depth, int[] nextLock, boolean locks, boolean grouped, boolean children) {
        budget--;
        int id = ++n;
        for (;;) {
            int dice = family && children && r.nextInt(3) == 0 ? 46 + r.nextInt(12) : r.nextInt(100);
            if (dice < 34) {
                var a = work(new GeneratedFlow.Node(GeneratedFlow.Kind.ACTION, id));
                if (r.nextInt(4) == 0) {
                    a.timeout = 300;
                }
                a.shared = a.compensable && r.nextInt(6) == 0;
                return a;
            } else if (dice < 46) {
                return each(work(new GeneratedFlow.Node(GeneratedFlow.Kind.EACH, id)));
            } else if (dice < 54 && children) {
                var c = work(new GeneratedFlow.Node(GeneratedFlow.Kind.CHILD, id));
                c.child = firstKid + r.nextInt(kids - firstKid);
                return c;
            } else if (dice < 58 && children) {
                var c = each(work(new GeneratedFlow.Node(GeneratedFlow.Kind.EACH_CHILD, id)));
                c.child = firstKid + r.nextInt(kids - firstKid);
                return c;
            } else if (dice < 61) {
                return new GeneratedFlow.Node(GeneratedFlow.Kind.TIMER, id);
            } else if (dice < 65) {
                return new GeneratedFlow.Node(GeneratedFlow.Kind.MESSAGE, id);
            } else if (dice < 77 && depth < 3 && budget > 0) {
                var p = new GeneratedFlow.Node(GeneratedFlow.Kind.PAR, id);
                p.bodies.add(block(depth + 1, nextLock, locks, grouped, children));
                p.bodies.add(block(depth + 1, nextLock, false, grouped, children));
                if (r.nextInt(5) == 0) {
                    p.bodies.add(block(depth + 1, nextLock, false, grouped, children));
                }
                Collections.shuffle(p.bodies, r);
                return p;
            } else if (dice < 83 && depth < 3 && budget > 0) {
                var c = new GeneratedFlow.Node(GeneratedFlow.Kind.CHOICE, id);
                c.bodies.add(block(depth + 1, nextLock, locks, grouped, children));
                c.bodies.add(block(depth + 1, nextLock, locks, grouped, children));
                return c;
            } else if (dice < 91 && locks && nextLock[0] < GeneratedFlow.LOCKS.size()) {
                var l = new GeneratedFlow.Node(GeneratedFlow.Kind.LOCK, id);
                l.lock = GeneratedFlow.LOCKS.get(nextLock[0]++);
                l.unlock = r.nextInt(4) != 0;
                l.bodies.add(block(depth + 1, nextLock, true, grouped, children));
                return l;
            } else if (dice < 94 && locks && nextLock[0] + 1 < GeneratedFlow.LOCKS.size()) {
                var l = new GeneratedFlow.Node(GeneratedFlow.Kind.OVERLAP, id);
                l.lock = GeneratedFlow.LOCKS.get(nextLock[0]++);
                l.lock2 = GeneratedFlow.LOCKS.get(nextLock[0]++);
                l.bodies.add(block(depth + 1, nextLock, false, grouped, children));
                l.bodies.add(block(depth + 1, nextLock, false, grouped, children));
                return l;
            } else if (dice >= 94 && !grouped && depth < 3) {
                var g = new GeneratedFlow.Node(GeneratedFlow.Kind.GROUP, id);
                if (r.nextInt(3) == 0) {
                    g.timeout = 600;
                }
                g.bodies.add(block(depth + 1, nextLock, locks, true, children));
                return g;
            }
        }
    }

    private GeneratedFlow.Node work(GeneratedFlow.Node node) {
        node.retries = r.nextInt(3) == 0 ? 1 + r.nextInt(2) : 0;
        node.compensable = r.nextInt(5) < 2;
        return node;
    }

    private GeneratedFlow.Node each(GeneratedFlow.Node node) {
        node.items = r.nextInt(8) == 0 ? 0 : 1 + r.nextInt(3);
        node.sequential = r.nextInt(3) == 0;
        node.maxConcurrency = !node.sequential && r.nextInt(3) == 0 ? 1 + r.nextInt(2) : 0;
        node.onFailure = switch (r.nextInt(5)) {
            case 0 -> "continue";
            case 1 -> "compensateAll";
            default -> "failFast";
        };
        return node;
    }
}
