package io.mateu.workflow.application.services;

import io.mateu.workflow.domain.Assignment;
import io.mateu.workflow.domain.DecisionRow;
import io.mateu.workflow.domain.HitPolicy;
import io.mateu.workflow.domain.Rule;
import io.mateu.workflow.domain.RuleType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuleValidatorTest {

    static RuleValidator validator;

    @BeforeAll
    static void init() throws IOException {
        validator = new RuleValidator();
        validator.init();
    }

    @Test
    void validExpressionRulePasses() {
        var rule = new Rule("r1", "Rule one", null, RuleType.EXPRESSION, 1, 0, List.of("orders"),
                "order.total > 100", List.of(new Assignment("discount", "order.total * 0.1")),
                null, null, null, null);

        assertThatCode(() -> validator.validate(rule)).doesNotThrowAnyException();
    }

    @Test
    void validDecisionTablePasses() {
        var rule = new Rule("r2", "Table", null, RuleType.DECISION_TABLE, 1, 0, null, null, null,
                List.of("customer.category"), List.of("cost"),
                List.of(new DecisionRow(List.of("VIP"), List.of("0"))), HitPolicy.FIRST);

        assertThatCode(() -> validator.validate(rule)).doesNotThrowAnyException();
    }

    @Test
    void expressionRuleWithoutThenFails() {
        var rule = new Rule("r3", "No then", null, RuleType.EXPRESSION, 1, 0, null,
                "true", null, null, null, null, null);

        assertThatThrownBy(() -> validator.validate(rule))
                .isInstanceOf(RuleValidator.RuleValidationException.class);
    }

    @Test
    void missingNameFails() {
        var rule = new Rule("r4", null, null, RuleType.EXPRESSION, 1, 0, null,
                null, List.of(new Assignment("out", "1")), null, null, null, null);

        assertThatThrownBy(() -> validator.validate(rule))
                .isInstanceOf(RuleValidator.RuleValidationException.class);
    }

    @Test
    void invalidJexlExpressionFails() {
        var rule = new Rule("r5", "Bad JEXL", null, RuleType.EXPRESSION, 1, 0, null,
                "order.total >", List.of(new Assignment("out", "1")), null, null, null, null);

        assertThatThrownBy(() -> validator.validate(rule))
                .isInstanceOf(RuleValidator.RuleValidationException.class)
                .hasMessageContaining("invalid JEXL");
    }

    @Test
    void rowArityMismatchFails() {
        var rule = new Rule("r6", "Bad table", null, RuleType.DECISION_TABLE, 1, 0, null, null, null,
                List.of("a", "b"), List.of("out"),
                List.of(new DecisionRow(List.of("*"), List.of("1"))), HitPolicy.FIRST);

        assertThatThrownBy(() -> validator.validate(rule))
                .isInstanceOf(RuleValidator.RuleValidationException.class)
                .hasMessageContaining("must have 2 cells");
    }

    @Test
    void invalidCellExpressionFails() {
        var rule = new Rule("r7", "Bad cell", null, RuleType.DECISION_TABLE, 1, 0, null, null, null,
                List.of("a"), List.of("out"),
                List.of(new DecisionRow(List.of("> "), List.of("1"))), HitPolicy.FIRST);

        assertThatThrownBy(() -> validator.validate(rule))
                .isInstanceOf(RuleValidator.RuleValidationException.class);
    }

    @Test
    void thenArityMismatchFails() {
        var rule = new Rule("r8", "Bad outputs", null, RuleType.DECISION_TABLE, 1, 0, null, null, null,
                List.of("a"), List.of("x", "y"),
                List.of(new DecisionRow(List.of("*"), List.of("1"))), HitPolicy.COLLECT);

        assertThatThrownBy(() -> validator.validate(rule))
                .isInstanceOf(RuleValidator.RuleValidationException.class)
                .hasMessageContaining("'then' must have 2 cells");
    }

    @Test
    void aMisspelledKeyInTheFileIsCaughtBeforeBinding() throws Exception {
        var document = new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                {"id": "t", "name": "T", "type": "decision-table", "hitpolicy": "COLLECT",
                 "inputs": ["a"], "outputs": ["b"], "rows": [{"when": ["*"], "then": ["1"]}]}
                """);

        assertThatThrownBy(() -> validator.validateSource(document, "rules/t.json"))
                .isInstanceOf(RuleValidator.RuleValidationException.class)
                .hasMessageContaining("rules/t.json");
    }

    @Test
    void aValidFileAndNoDocumentAtAllPassTheSourceCheck() throws Exception {
        var document = new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                {"id": "t", "name": "T", "type": "expression", "when": "true",
                 "then": [{"name": "ok", "expression": "true"}]}
                """);
        assertThatCode(() -> validator.validateSource(document, "t.json")).doesNotThrowAnyException();
        assertThatCode(() -> validator.validateSource(null, "t.json")).doesNotThrowAnyException();
    }

    private static Rule table(String... cells) {
        return new Rule("t", "Table", null, RuleType.DECISION_TABLE, 1, 0, null, null, null,
                List.of("category", "order.total"), List.of("discount"),
                java.util.Arrays.stream(cells).map(cell -> new DecisionRow(List.of(cell, "*"), List.of("0"))).toList(),
                HitPolicy.FIRST);
    }

    /**
     * After an operator a word outside quotes is a variable: with none of that name {@code != GOLD} is true for GOLD
     * too. It is said, and not refused: the table may compare with a process variable it does not declare.
     */
    @Test
    void aCellThatComparesWithAWordOutsideQuotesIsWarnedAboutAndStillValid() {
        for (var cell : List.of("!= GOLD", "==GOLD", ">= limits.min")) {
            var rule = table(cell);
            assertThatCode(() -> validator.validate(rule)).as(cell).doesNotThrowAnyException();
            org.assertj.core.api.Assertions.assertThat(validator.warnings(rule)).as(cell).singleElement().asString()
                    .startsWith("row 0 when[0]: ").contains("not an input of the table");
        }
        org.assertj.core.api.Assertions.assertThat(validator.warnings(table("*", ">= 2026-01-01"))).singleElement().asString()
                .startsWith("row 1 when[0]: ").contains("write >= '2026-01-01'");
    }

    @Test
    void aCellThatSaysWhatItMeansIsNotWarnedAbout() {
        org.assertj.core.api.Assertions.assertThat(validator.warnings(table("GOLD", "'GOLD'", "!= 'GOLD'", "!= ''", "> 10", "<= -1.5",
                "== true", "!= null", ">= order.total", "!= order.currency", "== category", ">= '2026-01-01'", "> 10 * 2", "*", ""))).isEmpty();
        org.assertj.core.api.Assertions.assertThat(validator.warnings(new Rule("r1", "Rule one", null, RuleType.EXPRESSION, 1, 0,
                null, "category != GOLD", List.of(new Assignment("out", "1")), null, null, null, null))).isEmpty();
    }
}
