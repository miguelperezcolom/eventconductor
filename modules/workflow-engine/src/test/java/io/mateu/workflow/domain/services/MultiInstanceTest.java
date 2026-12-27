package io.mateu.workflow.domain.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MultiInstanceTest {

    @Test
    void aValueThatIsAJsonObjectOrArrayIsReadAsStructure() {
        assertThat(MultiInstance.structured("[1, \"two\"]")).isEqualTo(List.of(1, "two"));
        assertThat(MultiInstance.structured(" {\"a\": {\"b\": 1}} \n")).isEqualTo(Map.of("a", Map.of("b", 1)));
        assertThat(MultiInstance.structured("[]")).isEqualTo(List.of());
        assertThat(MultiInstance.structured("plain")).isEqualTo("plain");
        assertThat(MultiInstance.structured("42")).isEqualTo("42");
        assertThat(MultiInstance.structured(null)).isNull();
    }

    /**
     * Jackson stops at the end of the first value, so each of these used to come back as that value alone —
     * {@code [4711]}, {@code []}, {@code {"a":1}} — and the rest of the text was gone.
     */
    @ParameterizedTest
    @ValueSource(strings = {"[4711] Login fails on Safari", "[ ] buy milk", "{\"a\":1} <- sample", "[1] [2]",
            "{\"a\":1}{\"b\":2}", "[x] done [y] pending", "{not json", "[1, 2"})
    void textThatOnlyStartsWithAJsonValueStaysTheTextItIs(String text) {
        assertThat(MultiInstance.structured(text)).isEqualTo(text);
    }

    @Test
    void aTypedScopeKeepsSuchTextWhole() {
        var scope = new LinkedHashMap<String, String>();
        scope.put("item", "[4711] Login fails on Safari");
        scope.put("room", "{\"number\":\"101\"}");

        assertThat(MultiInstance.typed(scope)).containsEntry("item", "[4711] Login fails on Safari")
                .containsEntry("room", Map.of("number", "101"));
    }

    private static String labelOf(String label, String sensitive) {
        var definition = io.mateu.workflow.application.services.SensitiveFixtures.definition("""
                id: cards
                name: Cards
                %s
                steps:
                  - { id: start, type: START, name: Start }
                  - id: charge
                    type: ACTION
                    name: Charge
                    topic: work
                    preconditionStepId: start
                    forEach: { items: cards, as: card, label: "%s" }
                """.formatted(sensitive, label));
        var process = io.mateu.workflow.domain.aggregates.Process.create("p-" + label.hashCode() + sensitive.length(), definition, "bk",
                java.util.List.of(new io.mateu.workflow.domain.aggregates.Variable("cards", "[\"4111\"]"),
                        new io.mateu.workflow.domain.aggregates.Variable("shop", "Main street")));
        var forEach = definition.steps().get(1).forEach();
        return MultiInstance.label(forEach, process, MultiInstance.scopeFor(forEach, "4111", 0));
    }

    /** A label is shown wherever its iteration is: one made from a sensitive value is masked. */
    @Test
    void aLabelMadeFromASensitiveValueIsMasked() {
        assertThat(labelOf("'Card ' + card", "sensitiveVariables: [cards]")).isEqualTo("••••");
        assertThat(labelOf("cards + '.'", "sensitiveVariables: [cards]")).isEqualTo("••••");
        assertThat(labelOf("'At ' + shop", "sensitiveVariables: [cards]")).isEqualTo("At Main street");
        assertThat(labelOf("'Card ' + card", "")).isEqualTo("Card 4111");
    }
}
