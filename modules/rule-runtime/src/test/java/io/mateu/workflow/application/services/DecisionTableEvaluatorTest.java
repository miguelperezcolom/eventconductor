package io.mateu.workflow.application.services;

import io.mateu.workflow.domain.DecisionRow;
import io.mateu.workflow.domain.HitPolicy;
import io.mateu.workflow.domain.Rule;
import io.mateu.workflow.domain.RuleType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DecisionTableEvaluatorTest {

    private final DecisionTableEvaluator evaluator =
            new DecisionTableEvaluator(new RuleExpressionEvaluator(), new CellConditionCompiler());

    private Rule shippingCosts(HitPolicy hitPolicy) {
        return new Rule("shipping-costs", "Shipping costs", null, RuleType.DECISION_TABLE, 1, 0, null,
                null, null,
                List.of("customer.category", "order.total"),
                List.of("shippingCost", "courier"),
                List.of(
                        new DecisionRow(List.of("VIP", "*"), List.of("0", "'express'")),
                        new DecisionRow(List.of("*", "> 100"), List.of("5", "'standard'")),
                        new DecisionRow(List.of("*", "*"), List.of("10", "'standard'"))),
                hitPolicy);
    }

    private Map<String, Object> facts(String category, int total) {
        return Map.of("customer", Map.of("category", category), "order", Map.of("total", total));
    }

    @Test
    void firstHitPolicyReturnsFirstMatchingRow() {
        var result = evaluator.evaluate(shippingCosts(HitPolicy.FIRST), facts("VIP", 50));

        assertThat(result.matched()).isTrue();
        assertThat(result.outputs()).containsEntry("shippingCost", 0).containsEntry("courier", "express");
        assertThat(result.collected()).hasSize(1);
    }

    @Test
    void fallbackRowMatchesWhenNothingElseDoes() {
        var result = evaluator.evaluate(shippingCosts(null), facts("STANDARD", 50));

        assertThat(result.outputs()).containsEntry("shippingCost", 10);
    }

    @Test
    void collectHitPolicyGathersAllMatchingRows() {
        var result = evaluator.evaluate(shippingCosts(HitPolicy.COLLECT), facts("VIP", 200));

        assertThat(result.matched()).isTrue();
        assertThat(result.collected()).hasSize(3);
        // merged view is last-write-wins in row order
        assertThat(result.outputs()).containsEntry("shippingCost", 10).containsEntry("courier", "standard");
    }

    private static Rule table(String input, String... cellThenOutput) {
        var rows = new java.util.ArrayList<DecisionRow>();
        for (int i = 0; i < cellThenOutput.length; i += 2) {
            rows.add(new DecisionRow(List.of(cellThenOutput[i]), List.of(cellThenOutput[i + 1])));
        }
        return new Rule("t", "t", null, RuleType.DECISION_TABLE, 1, 0, null, null, null,
                List.of(input), List.of("out"), rows, HitPolicy.FIRST);
    }

    private Object decide(Rule table, String name, String value) {
        var facts = new FactCoercer().toFacts(List.of(new io.mateu.workflow.dtos.Variable(name, value)));
        return evaluator.evaluate(table, facts).outputs().get("out");
    }

    /** 12F and 12D both parse as the double 12.0, so seat 12D used to be answered by the row for 12F. */
    @Test
    void aTextEndingInAJavaFloatSuffixIsNotANumber() {
        var seats = table("seat", "12F", "'window'", "12D", "'aisle'", "12", "'row'", "*", "'unknown'");

        assertThat(decide(seats, "seat", "12D")).isEqualTo("aisle");
        assertThat(decide(seats, "seat", "12F")).isEqualTo("window");
        assertThat(decide(seats, "seat", "12")).isEqualTo("row");
        assertThat(decide(seats, "seat", "12E")).isEqualTo("unknown");
    }

    /** Neither is the number 12 when the cell is: no row for a number answers a seat. */
    @Test
    void aNumericCellDoesNotMatchATextThatOnlyJavaReadsAsThatNumber() {
        var rows = table("seat", "12", "'row'", "*", "'unknown'");

        assertThat(decide(rows, "seat", "12D")).isEqualTo("unknown");
        assertThat(decide(rows, "seat", "12f")).isEqualTo("unknown");
        assertThat(decide(rows, "seat", "0xCp0")).isEqualTo("unknown");
    }

    /** The fact was 123 and the cell compiled to the JEXL literal 0123: the same text did not match itself. */
    @Test
    void aCodeWithLeadingZerosMatchesItself() {
        var codes = table("code", "0123", "'found'", "*", "'not found'");

        assertThat(decide(codes, "code", "0123")).isEqualTo("found");
        assertThat(decide(codes, "code", "123")).isEqualTo("not found");
    }

    /** JEXL's == reads '0123' as 123 when the other side is a number; a text that is not a number is not one here. */
    @Test
    void aCodeAndTheNumberItResemblesAreDifferentRows() {
        var codes = table("code", "123", "'the number'", "0123", "'the code'", "1E5", "'the reference'",
                "100000", "'a hundred thousand'", "*", "'neither'");

        assertThat(decide(codes, "code", "0123")).isEqualTo("the code");
        assertThat(decide(codes, "code", "123")).isEqualTo("the number");
        assertThat(decide(codes, "code", "1E5")).isEqualTo("the reference");
        assertThat(decide(codes, "code", "100000")).isEqualTo("a hundred thousand");
        assertThat(decide(codes, "code", "00123")).isEqualTo("neither");
    }

    /** Asking for an order is asking for a number: an operator cell still reads a zero-padded value as one. */
    @Test
    void operatorCellsStillCompareNumerically() {
        var zips = table("zip", "> 5000", "'north'", "*", "'south'");

        assertThat(decide(zips, "zip", "08001")).isEqualTo("north");
        assertThat(decide(zips, "zip", "04001")).isEqualTo("south");
    }

    /** A fact an embedder passes as text still equals the number it is written as. */
    @Test
    void aTextFactThatIsAPlainNumberEqualsThatNumber() {
        var rows = table("total", "100", "'hundred'", "*", "'other'");

        assertThat(evaluator.evaluate(rows, Map.of("total", "100")).outputs()).containsEntry("out", "hundred");
        assertThat(evaluator.evaluate(rows, Map.of("total", "0100")).outputs()).containsEntry("out", "other");
    }

    @Test
    void numericCellsStillCompareAsNumbers() {
        var amounts = table("total", "100", "'hundred'", "99.5", "'just under'", "12345678901234567890", "'huge'",
                "0.1234567890123456789", "'precise'", "*", "'other'");

        assertThat(decide(amounts, "total", "100")).isEqualTo("hundred");
        assertThat(decide(amounts, "total", "100.00")).isEqualTo("hundred");
        assertThat(decide(amounts, "total", "99.5")).isEqualTo("just under");
        assertThat(decide(amounts, "total", "99.50")).isEqualTo("just under");
        assertThat(decide(amounts, "total", "12345678901234567890")).isEqualTo("huge");
        // the neighbour a double cannot tell apart
        assertThat(decide(amounts, "total", "12345678901234567891")).isEqualTo("other");
        assertThat(decide(amounts, "total", "0.1234567890123456789")).isEqualTo("precise");
        assertThat(decide(amounts, "total", "VIP")).isEqualTo("other");
    }

    @Test
    void noMatchWhenNoRowApplies() {
        var rule = new Rule("r", "r", null, RuleType.DECISION_TABLE, 1, 0, null, null, null,
                List.of("order.total"), List.of("out"),
                List.of(new DecisionRow(List.of("> 1000"), List.of("1"))), HitPolicy.FIRST);

        var result = evaluator.evaluate(rule, Map.of("order", Map.of("total", 5)));

        assertThat(result.matched()).isFalse();
        assertThat(result.outputs()).isEmpty();
    }
}
