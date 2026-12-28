package io.mateu.workflow.e2e.generated;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** One generated case: the definitions, the processes and what happens to them. All of it comes from the seed. */
final class GeneratedCase {

    /** The actions, with how often each one comes up. */
    enum Do {
        ANSWER(38), FAIL(16), AGAIN(4), TIME(14), LONG_TIME(2), MESSAGE(5), RETRY(8), RETRY_STEP(4), RETRY_FROM(7),
        COMPLETE(4), CANCEL(2), PAUSE(2), RESUME(3), ROLL_BACK(1), STEP_OVER(2), RESTART_NODE(0), RESTART(1), START(6),
        /** Two operators act on the same process, or on a parent and its child, at the same moment. */
        TWO_AT_ONCE(3);

        final int weight;

        Do(int weight) {
            this.weight = weight;
        }
    }

    /** {@code a} picks what it is done to, among what there is by then: an action always means something. */
    record Act(Do what, int a) {
        @Override
        public String toString() {
            return what + ":" + a;
        }
    }

    record Start(int flow, int picks, boolean undo) {
    }

    long seed;
    List<GeneratedFlow> flows = new ArrayList<>();
    List<GeneratedFlow> kids = new ArrayList<>();
    List<Start> starts = new ArrayList<>();
    List<Act> acts = new ArrayList<>();
    /** Out of 100 tasks, how many the worker answers as it gets them. */
    int inline;
    int failing;

    /** From this seed on: more children, and more of what an operator does to them and to their parents. */
    static final long FAMILIES = 1_000_000_000L;
    private static final java.util.Map<Do, Integer> IN_FAMILIES = java.util.Map.of(Do.RETRY, 24, Do.RETRY_STEP, 8,
            Do.RETRY_FROM, 14, Do.CANCEL, 8, Do.RESTART, 8, Do.FAIL, 24);

    private static int weightOf(Do what, boolean family) {
        return family ? IN_FAMILIES.getOrDefault(what, what.weight) : what.weight;
    }

    static GeneratedCase of(long seed, int restarts) {
        var r = new Random(seed * 1_000_003L + 17);
        var c = new GeneratedCase();
        c.seed = seed;
        boolean family = seed >= FAMILIES;
        int kids = family ? 1 + r.nextInt(2) : r.nextInt(3) == 0 ? 1 + r.nextInt(3) : 0;
        var generator = new FlowGenerator(r, kids, family);
        for (int i = 0; i < kids; i++) {
            c.kids.add(generator.kid(i));
        }
        int flows = 1 + r.nextInt(2);
        for (int i = 0; i < flows; i++) {
            c.flows.add(generator.root());
        }
        if (c.kids.stream().anyMatch(kid -> kid.undoEnd)) {
            c.flows.forEach(flow -> flow.holdOnError = false); // it fails for good, and would keep the lock: as it says
        }
        c.shareALock(new Random(seed * 7_919L + 5));
        int processes = 1 + r.nextInt(3);
        for (int i = 0; i < processes; i++) {
            c.starts.add(new Start(r.nextInt(flows), r.nextInt(1 << 16), r.nextInt(2) == 0));
        }
        c.inline = r.nextInt(3) == 0 ? 60 : 0;
        c.failing = r.nextInt(30);
        int total = restarts;
        for (var what : Do.values()) {
            total += weightOf(what, family);
        }
        int many = 4 + r.nextInt(26);
        for (int i = 0; i < many; i++) {
            int dice = r.nextInt(total);
            var chosen = Do.RESTART_NODE;
            for (var what : Do.values()) {
                if (dice < weightOf(what, family)) {
                    chosen = what;
                    break;
                }
                dice -= weightOf(what, family);
            }
            c.acts.add(new Act(chosen, r.nextInt(1000)));
        }
        return c;
    }

    /**
     * Now and then a child needs a lock its parent takes on another branch: never one it is started inside of, nor one
     * its parent keeps to the end, or they would wait for each other by the author's fault.
     */
    private void shareALock(Random r) {
        for (int i = 0; i < kids.size(); i++) {
            int kid = i;
            var parents = flows.stream().filter(flow -> flow.starts(kid)).toList();
            if (kids.stream().anyMatch(flow -> flow.starts(kid)) || kids.get(i).startsChildren() || r.nextInt(3) == 0
                    || !parents.stream().allMatch(flow -> flow.processLock == null && flow.startsOutsideItsSections(kid))) {
                continue;
            }
            var taken = parents.stream().flatMap(flow -> flow.locks().stream()).distinct().sorted().toList();
            if (!taken.isEmpty()) {
                kids.get(i).processLock = taken.get(r.nextInt(taken.size()));
            }
        }
    }

    GeneratedCase copy() {
        var c = new GeneratedCase();
        c.seed = seed;
        flows.forEach(flow -> c.flows.add(flow.copy()));
        kids.forEach(flow -> c.kids.add(flow.copy()));
        c.starts.addAll(starts);
        c.acts.addAll(acts);
        c.inline = inline;
        c.failing = failing;
        return c;
    }
}
