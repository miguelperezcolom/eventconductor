package io.mateu.workflow.e2e.generated;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * Plays the cases of a range of seeds, one after another, and reduces the first failures of each kind.
 */
final class GeneratedCasesRunner {

    /** @param failures the seeds that failed, by what went wrong
     *  @param stories  the first failures, reduced: the seed, the definitions and the sequence */
    record Outcome(long passed, TreeMap<String, List<Long>> failures, List<String> stories, TreeMap<String, Integer> processes) {
    }

    private GeneratedCasesRunner() {
    }

    /** @param store {@code memory}, {@code jpa} or {@code mongo}; {@code restarts}: how often the node restarts, 0 never */
    static Outcome play(String store, long first, long many, int restarts) {
        var outcome = new SoFar();
        var engine = new EngineAtWork(store);
        try {
            for (long seed = first; seed < first + many; seed++) {
                if (seed > first && (seed - first) % (store.equals("memory") ? 250 : 150) == 0) {
                    engine.fresh();
                }
                var player = new CasePlayer(engine, GeneratedCase.of(seed, restarts));
                var problems = player.play();
                player.processes.forEach(p -> outcome.processes.merge(String.valueOf(p.status), 1, Integer::sum));
                if (problems.isEmpty()) {
                    outcome.passed++;
                    continue;
                }
                var kind = problems.getFirst().kind();
                var seen = outcome.failures.computeIfAbsent(kind, k -> new ArrayList<>());
                seen.add(seed);
                engine.fresh(); // whatever it left behind is not the next one's
                if (seen.size() <= Integer.getInteger("generated.reduce", 3)) {
                    outcome.stories.add(reduced(engine, seed, kind, restarts, player.story()));
                    System.out.println(outcome.stories.getLast());
                }
            }
        } finally {
            engine.close();
        }
        return new Outcome(outcome.passed, outcome.failures, outcome.stories, outcome.processes);
    }

    private static final class SoFar {
        long passed;
        final TreeMap<String, List<Long>> failures = new TreeMap<>();
        final List<String> stories = new ArrayList<>();
        final TreeMap<String, Integer> processes = new TreeMap<>();
    }

    /** What two operators do at once does not always end the same way: then the story is the one that was seen. */
    private static String reduced(EngineAtWork engine, long seed, String kind, int restarts, String asSeen) {
        var small = new CasePlayer(engine, CaseReducer.reduce(engine, GeneratedCase.of(seed, restarts), kind));
        var problems = small.play();
        engine.fresh();
        return "════ seed " + seed + " (restarts " + restarts + "): " + kind + "\n" + (problems.isEmpty() ? asSeen : small.story());
    }
}
