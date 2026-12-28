package io.mateu.workflow.e2e.generated;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Definitions made up from a seed (sections, forEach, children, groups, compensations), several processes of them, and
 * a sequence of answers, failures, clocks and operators; and what must be true of any of them. The same seeds every
 * time: how to play others, or to play them on a database, is in TESTING.md.
 */
class GeneratedCasesE2eTest {

    @Test
    void inMemory() {
        everyCaseEndsWell("memory", 1, 1000, 0);
    }

    /** Mostly children, and operators at them and at their parents. */
    @Test
    void families() {
        everyCaseEndsWell("memory", GeneratedCase.FAMILIES, 450, 0);
    }

    /** The node is restarted now and then: what the database holds is all there is. */
    @Test
    void onADatabaseWithRestarts() {
        everyCaseEndsWell("jpa", 1, 30, 6);
    }

    /**
     * Ones from further on that went wrong once: a child of a failed group, a cancel in the middle of an undoing, a child
     * picked up while its parent waited to retry it, an undoing that was given its lock as a step it had cancelled.
     */
    @Test
    void theOnesThatWentWrongOnce() {
        for (long seed : new long[]{1496, 1683, 2290, 6529, 601352}) {
            var outcome = GeneratedCasesRunner.play("memory", seed, 1, 0);
            assertThat(outcome.failures()).as(String.join("\n", outcome.stories())).isEmpty();
        }
    }

    /** Any other seeds, on any store: {@code -Dgenerated.many=…}, see TESTING.md. */
    @Test
    @EnabledIfSystemProperty(named = "generated.many", matches = "\\d+")
    void asAskedFor() {
        var store = System.getProperty("generated.store", "memory");
        long first = Long.getLong("generated.first", 1);
        long many = Long.getLong("generated.many");
        var outcome = GeneratedCasesRunner.play(store, first, many, Integer.getInteger("generated.restarts", 0));
        System.out.println("GENERATED " + store + " seeds " + first + ".." + (first + many - 1) + ": passed "
                + outcome.passed() + "; processes " + outcome.processes() + "; failures " + outcome.failures());
        assertThat(outcome.failures()).as(String.join("\n", outcome.stories())).isEmpty();
    }

    private static void everyCaseEndsWell(String store, long first, long many, int restarts) {
        var outcome = GeneratedCasesRunner.play(store, first, many, restarts);
        assertThat(outcome.failures()).as(String.join("\n", outcome.stories())).isEmpty();
        assertThat(outcome.passed()).isEqualTo(many);
        assertThat(outcome.processes()).as("the cases reach every end").containsKeys("COMPLETED", "COMPENSATED", "CANCELLED");
    }
}
