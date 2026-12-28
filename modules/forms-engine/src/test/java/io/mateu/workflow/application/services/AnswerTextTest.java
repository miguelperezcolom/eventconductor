package io.mateu.workflow.application.services;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** What an answer reads as once it is a process variable. */
class AnswerTextTest {

    @Test
    void aNumberIsWrittenOutWithItsDigits() {
        assertThat(AnswerText.of(new BigDecimal("12345678.90"))).isEqualTo("12345678.90");
        assertThat(AnswerText.of(new BigDecimal("0.0000005"))).isEqualTo("0.0000005");
        // A page's state comes through a double: it cannot have more digits than that, but no exponent either.
        assertThat(AnswerText.of(12345678.9)).isEqualTo("12345678.9");
        assertThat(AnswerText.of(0.0005)).isEqualTo("0.0005");
        assertThat(AnswerText.of(7)).isEqualTo("7");
        assertThat(AnswerText.of(1234.5)).isEqualTo("1234.5");
        assertThat(AnswerText.of(new BigInteger("123456789012345678901234567890"))).isEqualTo("123456789012345678901234567890");
        // Not written out into a thousand million digits.
        assertThat(AnswerText.of(new BigDecimal("1e999999999"))).hasSizeLessThan(20);
    }

    @Test
    void aListOrAnObjectIsJson() {
        assertThat(AnswerText.of(List.of("VIP", "Sea view, balcony"))).isEqualTo("[\"VIP\",\"Sea view, balcony\"]");
        assertThat(AnswerText.of(new String[] {"a", "b"})).isEqualTo("[\"a\",\"b\"]");
        assertThat(AnswerText.of(Map.of("from", new BigDecimal("12345678.90")))).startsWith("{\"from\":12345678.9");
        assertThat(AnswerText.of(Arrays.asList("a", null))).isEqualTo("[\"a\",null]");
    }

    @Test
    void anythingElseIsItsText() {
        assertThat(AnswerText.of("1.10")).isEqualTo("1.10");
        assertThat(AnswerText.of(true)).isEqualTo("true");
        assertThat(AnswerText.of("")).isEmpty();
        assertThat(AnswerText.of(null)).isNull();
    }
}
