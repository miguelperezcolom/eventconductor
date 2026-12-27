package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What the engine could write and never read back is refused before it is written, on any database. */
class StatementLimitTextTest {

    @Test
    void theLongestTextOfAJsonDocument() {
        assertThat(StatementLimit.longestText("[]")).isZero();
        assertThat(StatementLimit.longestText("[{\"a\":\"bcd\"},{\"ef\":\"\"}]")).isEqualTo(3);
        assertThat(StatementLimit.longestText("[\"\\\"\\\\\\u00e1x\",\"yy\"]")).as("escapes").isEqualTo(4);
    }

    @Test
    void aValueTooLongToReadBackIsRefused() {
        var limit = new StatementLimit(null);
        assertThatThrownBy(() -> limit.check("The variables of process p", "[\"" + "x".repeat(StatementLimit.LONGEST_TEXT + 1) + "\"]"))
                .hasMessageContaining("more than 20000000 characters");
    }
}
