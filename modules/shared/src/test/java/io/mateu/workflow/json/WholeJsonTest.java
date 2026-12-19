package io.mateu.workflow.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
}
