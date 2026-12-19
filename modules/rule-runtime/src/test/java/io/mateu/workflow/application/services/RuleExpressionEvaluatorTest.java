package io.mateu.workflow.application.services;

import org.apache.commons.jexl3.JexlException;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuleExpressionEvaluatorTest {

    private final RuleExpressionEvaluator evaluator = new RuleExpressionEvaluator();

    @Test
    void evaluatesArithmeticOverNestedFacts() {
        var facts = Map.<String, Object>of("order", Map.of("total", 200));

        assertThat(evaluator.eval("order.total * 0.1", facts)).isEqualTo(20.0);
    }

    @Test
    void predicateIsTrueForBooleanTrue() {
        var facts = Map.<String, Object>of("order", Map.of("total", 200));

        assertThat(evaluator.evalPredicate("order.total > 100", facts)).isTrue();
        assertThat(evaluator.evalPredicate("order.total > 500", facts)).isFalse();
    }

    @Test
    void predicateFollowsWorkflowTruthinessForStrings() {
        assertThat(evaluator.evalPredicate("'yes'", Map.of())).isTrue();
        assertThat(evaluator.evalPredicate("'false'", Map.of())).isFalse();
        assertThat(evaluator.evalPredicate("''", Map.of())).isFalse();
    }

    @Test
    void parseRejectsInvalidExpressions() {
        assertThatThrownBy(() -> evaluator.parse("order.total >")).isInstanceOf(JexlException.class);
    }

    @Test
    void parseAcceptsValidExpressions() {
        evaluator.parse("customer.category == 'VIP' && order.total > 100");
    }

    // Rule expressions are untrusted (imported from git / edited in the UI). The engine must run
    // sandboxed (JexlPermissions.RESTRICTED) so an expression cannot reach System, Runtime or
    // reflection — otherwise a rule author has arbitrary code execution on the rules service.
    // RESTRICTED leaves the forbidden method unresolved, so the dangerous call never runs and the
    // sub-expression collapses to null instead of yielding a live Class/Runtime handle.

    @Test
    void blocksReflectivePivotFromFact() {
        var facts = Map.<String, Object>of("order", Map.of("total", 200));

        // getClass() may resolve, but the pivot to Class.forName — the actual RCE vector — is blocked.
        assertThat(evaluator.eval("order.getClass().forName('java.lang.Runtime')", facts)).isNull();
    }

    @Test
    void blocksSystemExit() {
        var facts = Map.<String, Object>of("code", 1);

        assertThat(evaluator.eval("''.getClass().forName('java.lang.System')", facts)).isNull();
    }

    // RESTRICTED says which classes a rule reaches; java.lang.String is one of them, and can be asked for
    // gigabytes or for hours of java.util.regex backtracking. The shared sandbox bounds its methods.

    @Test
    void aMethodOnTextCannotAllocateWithoutBoundOrBacktrack() {
        var facts = Map.<String, Object>of("name", "a".repeat(100) + "!", "tags", java.util.List.of("vip"));

        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> {
            assertThatThrownBy(() -> evaluator.eval("'ab'.repeat(2147483647)", facts))
                    .isInstanceOf(io.mateu.workflow.expression.ExpressionBudget.BudgetExceededException.class);
            assertThatThrownBy(() -> evaluator.eval("'%999999999d'.formatted(1)", facts))
                    .hasStackTraceContaining("is not available in an expression");
            assertThatThrownBy(() -> evaluator.eval("(1..2000000000).toArray().length > 0 || tags.addAll(tags)", facts))
                    .hasStackTraceContaining("is not available in an expression");
            assertThat(evaluator.eval("name.matches('(.*a){25}')", facts)).isEqualTo(false);
        });
    }

    @Test
    void theMethodsARuleWouldCallStillWork() {
        var facts = Map.<String, Object>of("name", "Ada Lovelace", "tags", java.util.List.of("vip", "new"));

        assertThat(evaluator.evalPredicate("name.startsWith('Ada') && name.toLowerCase().contains('love')", facts)).isTrue();
        assertThat(evaluator.evalPredicate("tags.contains('vip') && tags.size() == 2", facts)).isTrue();
        assertThat(evaluator.evalPredicate("['vip', 'gold'].contains(tags[0])", facts)).isTrue();
        assertThat(evaluator.eval("name.replace(' ', '_')", facts)).isEqualTo("Ada_Lovelace");
        assertThat(evaluator.evalPredicate("name.matches('[A-Z][a-z]+ [A-Z][a-z]+')", facts)).isTrue();
    }

    @Test
    void blocksRuntimeExec() {
        assertThat(evaluator.eval("''.getClass().forName('java.lang.Runtime')", Map.of())).isNull();
    }
}
