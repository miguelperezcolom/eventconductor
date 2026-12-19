package io.mateu.workflow.application.services;

import io.mateu.workflow.dtos.Variable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class FactCoercerTest {

    private final FactCoercer coercer = new FactCoercer();

    @Test
    void coercesNumbersBooleansAndStrings() {
        assertThat(coercer.coerce("42")).isEqualTo(42L);
        assertThat(coercer.coerce("42.5")).isEqualTo(new BigDecimal("42.5"));
        assertThat(coercer.coerce("-3")).isEqualTo(-3L);
        assertThat(coercer.coerce(" 7 ")).isEqualTo(7L);
        assertThat(coercer.coerce("true")).isEqualTo(true);
        assertThat(coercer.coerce("VIP")).isEqualTo("VIP");
        assertThat(coercer.coerce(null)).isNull();
    }

    /**
     * Everything here used to be a number because {@code Double.parseDouble} takes it: Java's float suffixes
     * (seats 12D and 12F were both 12.0), exponents, hexadecimal floats, NaN — and a code with leading zeros
     * lost them. They are what they were written as.
     */
    @ParameterizedTest
    @ValueSource(strings = {"12D", "12F", "3f", "1E5", "1e-3", "0x1p3", "NaN", "Infinity", "-Infinity", "0123",
            "007", "+5", "1.", ".5", "1_000", "1,5", "-0", "-0.0", "12 34"})
    void whatIsNotAPlainDecimalLiteralStaysText(String text) {
        assertThat(coercer.coerce(text)).isEqualTo(text);
    }

    @Test
    void numbersAreHeldExactly() {
        // twenty digits: beyond a long, and a double keeps seventeen of them
        assertThat(coercer.coerce("12345678901234567890")).isEqualTo(new BigInteger("12345678901234567890"));
        assertThat(coercer.coerce("9223372036854775807")).isEqualTo(Long.MAX_VALUE);
        assertThat(coercer.coerce("0.1234567890123456789")).isEqualTo(new BigDecimal("0.1234567890123456789"));
        // the scale is part of what was written: 1.10 is not 1.1 when it comes back out
        assertThat(coercer.coerce("1.10")).hasToString("1.10");
        assertThat(coercer.coerce("0.50")).hasToString("0.50");
    }

    @ParameterizedTest
    @ValueSource(strings = {"42", "-3", "0", "1.10", "100.00", "0.0000001", "12345678901234567890", "true", "false",
            "VIP", "12D", "1E5", "0123", "[4711] Login fails on Safari", "{not json", ""})
    void aCoercedValueGoesBackToTheTextItWas(String text) {
        assertThat(FactCoercer.asVariableValue(coercer.coerce(text))).isEqualTo(text);
    }

    @Test
    void outputsBecomeVariableValues() {
        assertThat(FactCoercer.asVariableValue(null)).isNull();
        assertThat(FactCoercer.asVariableValue(20.0)).isEqualTo("20.0");
        // never scientific notation: a BigDecimal prints 1E+3 on its own
        assertThat(FactCoercer.asVariableValue(new BigDecimal("1E+3"))).isEqualTo("1000");
        // structure as JSON — what coerce reads back — not as Java's {a=1}
        assertThat(FactCoercer.asVariableValue(coercer.coerce("{\"a\": 1, \"b\": [1.10, \"x\"]}")))
                .isEqualTo("{\"a\":1,\"b\":[1.10,\"x\"]}");
        assertThat(FactCoercer.asVariableValue(new int[]{1, 2})).isEqualTo("[1,2]");
    }

    @Test
    void coercesJsonPayloads() {
        assertThat(coercer.coerce("{\"total\": 200}")).isEqualTo(Map.of("total", 200));
        assertThat(coercer.coerce("[1, 2]")).isEqualTo(List.of(1, 2));
        assertThat(coercer.coerce("{not json")).isEqualTo("{not json");
        // a payload is the whole text: one that only starts like JSON lost everything after the first value
        assertThat(coercer.coerce("[4711] Login fails on Safari")).isEqualTo("[4711] Login fails on Safari");
        assertThat(coercer.coerce("{\"a\":1} <- sample")).isEqualTo("{\"a\":1} <- sample");
    }

    @Test
    void dottedNamesBecomeNestedMaps() {
        var facts = coercer.toFacts(List.of(
                new Variable("order.total", "200"),
                new Variable("order.currency", "EUR"),
                new Variable("vip", "true")));

        assertThat(facts).containsEntry("order", Map.of("total", 200L, "currency", "EUR"));
        assertThat(facts).containsEntry("vip", true);
    }

    @Test
    void plainNameOverriddenByNestedNameStillWorks() {
        var facts = coercer.toFacts(List.of(
                new Variable("order", "plain"),
                new Variable("order.total", "5")));

        assertThat(facts).containsEntry("order", Map.of("total", 5L));
    }
}
