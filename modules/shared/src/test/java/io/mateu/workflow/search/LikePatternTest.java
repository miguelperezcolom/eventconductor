package io.mateu.workflow.search;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** A filter's text is not a pattern: what LIKE reads as a wildcard is escaped before it gets there. */
class LikePatternTest {

    @Test
    void theWildcardsAndTheEscapeItselfAreEscaped() {
        assertThat(LikePattern.escape("50%_off!")).isEqualTo("50!%!_off!!");
        assertThat(LikePattern.escape("order-1")).isEqualTo("order-1");
        // A backslash is no escape here, on any database: the statement names '!' as the one.
        assertThat(LikePattern.escape("a\\b")).isEqualTo("a\\b");
    }

    @Test
    void containingLowersTheTextAndWrapsItInWildcardsOfItsOwn() {
        assertThat(LikePattern.containing("ORD_1")).isEqualTo("%ord!_1%");
        assertThat(LikePattern.containing("%")).isEqualTo("%!%%");
    }

    @Test
    void startingWithKeepsTheCase() {
        assertThat(LikePattern.startingWith("parent:")).isEqualTo("parent:%");
        assertThat(LikePattern.startingWith("A_b")).isEqualTo("A!_b%");
    }
}
