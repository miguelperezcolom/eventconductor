package io.mateu.workflow.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WholeJsonTest {

    @Test
    void readsATextThatIsOneJsonValue() throws Exception {
        assertThat(WholeJson.read("{\"a\":1}")).isEqualTo(Map.of("a", 1));
        assertThat(WholeJson.read(" [1, \"two\"] \n")).isEqualTo(List.of(1, "two"));
        assertThat(WholeJson.read("42")).isEqualTo(42);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[4711] Login fails on Safari", "[ ] buy milk", "{\"a\":1} <- sample", "[1] [2]",
            "{\"a\":1}{\"b\":2}", "2024-01-15", "12 monkeys", "\"quoted\" and more"})
    void refusesAJsonValueFollowedByAnythingElse(String text) {
        assertThatThrownBy(() -> WholeJson.read(text)).isInstanceOf(JsonProcessingException.class);
    }

    @Test
    void decimalsKeepEveryDigitTheyWereWrittenWith() throws Exception {
        for (var json : List.of("{\"amount\":1234567890123456.78}", "[1.10,100.00,0.1]", "{\"n\":12345678901234567890.123456789}")) {
            assertThat(WholeJson.write(WholeJson.read(json))).isEqualTo(json);
        }
    }

    @Test
    void numbersAreWrittenWithoutAnExponent() throws Exception {
        assertThat(WholeJson.write(Map.of("a", 1.25000005E7d))).isEqualTo("{\"a\":12500000.5}");
        assertThat(WholeJson.write(List.of(1e-7d, 1e20f, new BigDecimal("1E+5")))).isEqualTo("[0.00000010,100000000000000000000,100000]");
        assertThat(WholeJson.plain(new BigDecimal("1E+5"))).isEqualTo("100000");
        assertThat(WholeJson.plain(12_500_000.5d)).isEqualTo("12500000.5");
    }

    @Test
    void anAbsurdExponentIsNotWrittenOut() {
        assertThat(WholeJson.plain(new BigDecimal("1E+999999999"))).isEqualTo("1E+999999999");
    }

    @Test
    void ordinaryNumbersAreWrittenAsTheyWere() throws Exception {
        var plain = new com.fasterxml.jackson.databind.ObjectMapper();
        for (var value : List.<Object>of(0, 1, -7, 42L, Long.MAX_VALUE, 0.0d, 1.5d, 120.0d, -9.99d, 1234567.89d, 0.001d,
                1.5f, new BigDecimal("10.50"), true, "text", List.of(1, 2.5), Map.of("a", 1.5), Double.NaN)) {
            assertThat(WholeJson.write(value)).isEqualTo(plain.writeValueAsString(value));
        }
    }

    @Test
    void readFirstTakesTheValueATextBeginsWith() throws Exception {
        assertThat(WholeJson.readFirst("{\"a\":1} <- sample")).isEqualTo(Map.of("a", 1));
    }
}
