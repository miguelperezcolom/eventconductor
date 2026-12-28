package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.RuleSource;
import io.mateu.workflow.domain.Assignment;
import io.mateu.workflow.domain.Rule;
import io.mateu.workflow.domain.RuleType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuleEvaluatorTest {

    private Rule expressionRule(String id, int salience, String when, String outputName, String expression) {
        return new Rule(id, id, null, RuleType.EXPRESSION, 1, salience, List.of("pricing"),
                when, List.of(new Assignment(outputName, expression)), null, null, null, null);
    }

    private final RuleSource source = new RuleSource() {
        final List<Rule> rules = List.of(
                expressionRule("base-price", 10, null, "price", "units * 5"),
                expressionRule("bulk-discount", 5, "units > 10", "price", "price * 0.9"));

        @Override
        public Optional<Rule> findById(String id) {
            return rules.stream().filter(rule -> rule.id().equals(id)).findFirst();
        }

        @Override
        public List<Rule> findAll() {
            return rules;
        }
    };

    @Test
    void evaluatesByIdThroughTheSource() {
        var result = new RuleEvaluator(source).evaluate("base-price", Map.of("units", 3));

        assertThat(result.outputs()).containsEntry("price", 15);
    }

    @Test
    void evaluateByTagChainsBySalienceEnrichingFacts() {
        var outputs = new RuleEvaluator(source).evaluateByTag("pricing", Map.of("units", 20));

        // base-price (salience 10) runs first, bulk-discount sees its output
        assertThat(outputs).containsEntry("price", 90.0);
    }

    @Test
    void unknownRuleIdFails() {
        assertThatThrownBy(() -> new RuleEvaluator(source).evaluate("nope", Map.of()))
                .isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void withoutSourceOnlyDirectEvaluationWorks() {
        var evaluator = new RuleEvaluator();

        assertThat(evaluator.evaluate(expressionRule("r", 0, null, "out", "1"), Map.of()).outputs())
                .containsEntry("out", 1);
        assertThatThrownBy(() -> evaluator.evaluate("r", Map.of())).isInstanceOf(IllegalStateException.class);
    }

    /** The envelope of a value nobody here can open is not the value: only a rule that reads it fails. */
    @Test
    void aSealedFactFailsTheRulesThatReadItAndNoOther() {
        var sealed = "ec:enc:v1:k7:AAAA";
        var facts = new FactCoercer().toFacts(java.util.List.of(
                new io.mateu.workflow.dtos.Variable("income", sealed),
                new io.mateu.workflow.dtos.Variable("order.card", sealed),
                new io.mateu.workflow.dtos.Variable("order.total", "10"),
                new io.mateu.workflow.dtos.Variable("name", "Ana")));
        var expressions = new RuleExpressionEvaluator();

        for (var reads : java.util.List.of("income > 1000", "income", "income.length() > 3", "name == 'Ana' && income != null",
                "order.card == '4111'", "order")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> expressions.eval(reads, facts)).as(reads)
                    .isInstanceOf(SealedFactException.class).hasMessageContaining("workflow.encryption.keys.k7")
                    .hasMessageNotContaining("AAAA");
        }
        org.assertj.core.api.Assertions.assertThat(expressions.eval("order.total + 1", facts)).hasToString("11");
        org.assertj.core.api.Assertions.assertThat(expressions.eval("name + ' income'", facts)).isEqualTo("Ana income");
    }

    /** What the guide says of amounts: whole numbers divide whole, and how to write it so that they do not. */
    @Test
    void aDivisionOfWholeNumbersIsWholeUnlessTheExpressionSaysOtherwise() {
        var expressions = new RuleExpressionEvaluator();
        java.util.function.BiFunction<String, String, String> of = (expression, amount) -> FactCoercer.asVariableValue(
                expressions.eval(expression, new FactCoercer().toFacts(java.util.List.of(new io.mateu.workflow.dtos.Variable("amount", amount)))));

        org.assertj.core.api.Assertions.assertThat(of.apply("amount / 100 * 21", "150")).isEqualTo("21");
        org.assertj.core.api.Assertions.assertThat(of.apply("amount * 21 / 100", "150")).isEqualTo("31");
        for (var amount : java.util.List.of("150", "150.00")) {
            for (var written : java.util.List.of("amount * 0.21", "amount / 100.0 * 21", "amount * 21 / 100.0")) {
                org.assertj.core.api.Assertions.assertThat(new java.math.BigDecimal(of.apply(written, amount)))
                        .as(written + " with " + amount).isEqualByComparingTo("31.5");
            }
        }
    }
}
