package io.mateu.workflow.application.services;

import org.apache.commons.jexl3.JexlBuilder;
import org.apache.commons.jexl3.JexlException;
import org.apache.commons.jexl3.MapContext;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.NoSuchElementException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class RuleFailuresTest {

    private static JexlException failureOf(String expression) {
        return catchThrowableOfType(JexlException.class, () -> new JexlBuilder().strict(true).silent(false).create()
                .createExpression(expression).evaluate(new MapContext(Map.of("nights", 3))));
    }

    @Test
    void aFailureOfTheRuleItselfIsToldInItsOwnWords() {
        assertThat(RuleFailures.describe(new NoSuchElementException("Rule not found: discount")))
                .isEqualTo("Rule not found: discount");
    }

    @Test
    void anExpressionThatNamesWhatIsNotThereSaysWhat() {
        assertThat(RuleFailures.describe(failureOf("guests > 2"))).contains("guests");
    }

    @Test
    void anyOtherFailureSaysItsTypeAndTheOnesBehindIt() {
        assertThat(RuleFailures.describe(new IllegalStateException("x", new ArithmeticException("y"))))
                .isEqualTo("An expression of the rule failed (IllegalStateException, ArithmeticException)");
    }

    @Test
    void anExpressionThatFailsSaysWhereItIs() {
        var place = new JexlException(new org.apache.commons.jexl3.JexlInfo("rule", 2, 7), "x", new ArithmeticException("y"));
        assertThat(RuleFailures.describe(place)).startsWith("An expression of the rule failed at line 2, column 7")
                .contains("ArithmeticException");
    }
}
