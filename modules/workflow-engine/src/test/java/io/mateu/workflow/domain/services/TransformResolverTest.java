package io.mateu.workflow.domain.services;

import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.core.infra.JsonSerializer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TransformResolverTest {

    private static Step transform(String set) {
        return JsonSerializer.pojoFromJson("""
                {"id": "write-welcome", "type": "TRANSFORM", "name": "Write the welcome", "set": %s}"""
                .formatted(set), Step.class);
    }

    private static Process process(Variable... variables) {
        return Process.builder().id("p-1").businessKey("WELCOME-1").variables(List.of(variables)).build();
    }

    private static String written(TransformResolver.Result result, String name) {
        return result.written().stream().filter(v -> v.name().equals(name)).findFirst()
                .map(Variable::value).orElse(null);
    }

    @Test
    void readsAFieldOffAVariableThatHoldsAJsonObject() {
        var result = TransformResolver.resolve(
                transform("{\"guest\": \"${booking.guest}\", \"line\": \"Welcome, ${booking.guest}! Room ${booking.room}\"}"),
                process(new Variable("booking", "{\"guest\": \"Alba Ruiz\", \"room\": 412}")), "x-1");

        assertThat(result.error()).isNull();
        assertThat(written(result, "guest")).isEqualTo("Alba Ruiz");
        assertThat(written(result, "line")).isEqualTo("Welcome, Alba Ruiz! Room 412");
    }

    @Test
    void readsAFieldOffANestedObjectAndAnArray() {
        var result = TransformResolver.resolve(
                transform("{\"city\": \"${booking.address.city}\", \"first\": \"${booking.extras[0].name}\"}"),
                process(new Variable("booking",
                        "{\"address\": {\"city\": \"Palma\"}, \"extras\": [{\"name\": \"spa\"}]}")), "x-1");

        assertThat(result.error()).isNull();
        assertThat(written(result, "city")).isEqualTo("Palma");
        assertThat(written(result, "first")).isEqualTo("spa");
    }

    @Test
    void plainTextVariablesStayText() {
        var result = TransformResolver.resolve(transform("{\"greeting\": \"Hello ${guest}\", \"copy\": \"${note}\"}"),
                process(new Variable("guest", "Tom"), new Variable("note", "{not json")), "x-1");

        assertThat(result.error()).isNull();
        assertThat(written(result, "greeting")).isEqualTo("Hello Tom");
        assertThat(written(result, "copy")).isEqualTo("{not json");
    }

    @Test
    void aMissingFieldStillFailsTheStep() {
        var result = TransformResolver.resolve(transform("{\"guest\": \"${booking.guest}\"}"),
                process(new Variable("booking", "{\"room\": 412}")), "x-1");

        assertThat(result.error()).contains("set.guest rendered to null");
        assertThat(result.written()).isEmpty();
    }
}
