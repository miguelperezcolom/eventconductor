package io.mateu.workflow.worker.api;

import io.mateu.workflow.dtos.Variable;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VariableBindingTest {

    record Ticket(String title, List<String> tags, Integer priority, Boolean open) {
    }

    private final VariableBinding binding = new VariableBinding(null);

    @Test
    void aTypedAttributeIsReadFromAValueThatIsJson() {
        var ticket = binding.toInput(List.of(new Variable("title", "[4711] Login fails"),
                new Variable("tags", "[\"safari\", \"login\"]"), new Variable("priority", " 3 "),
                new Variable("open", "true")), Ticket.class);

        assertThat(ticket).isEqualTo(new Ticket("[4711] Login fails", List.of("safari", "login"), 3, true));
    }

    /**
     * "Read as JSON" stopped at the first value: {@code [4711] Login fails} bound to a list as {@code [4711]}
     * and {@code 12 monkeys} to an integer as 12. A value that is not JSON from end to end is its text, and a
     * text that cannot be the declared type is a binding error that says so.
     */
    @Test
    void aValueThatOnlyStartsWithJsonIsNotBoundToWhatItStartsWith() {
        assertThatThrownBy(() -> binding.toInput(List.of(new Variable("tags", "[4711] Login fails")), Ticket.class))
                .isInstanceOf(VariableBinding.BindingException.class);
        assertThatThrownBy(() -> binding.toInput(List.of(new Variable("priority", "12 monkeys")), Ticket.class))
                .isInstanceOf(VariableBinding.BindingException.class);
    }

    /** A number a worker returns is written as the engine writes its own: every digit, and no exponent. */
    @org.junit.jupiter.api.Test
    void aNumberIsWrittenWithoutAnExponent() {
        var output = new java.util.LinkedHashMap<String, Object>();
        output.put("read", new java.math.BigDecimal("1E+5"));
        output.put("price", new java.math.BigDecimal("1.10"));
        output.put("total", 12500000.5d);
        output.put("count", 7);
        org.assertj.core.api.Assertions.assertThat(new VariableBinding(new com.fasterxml.jackson.databind.ObjectMapper()).toVariables(output))
                .extracting(io.mateu.workflow.dtos.Variable::value).containsExactly("100000", "1.10", "12500000.5", "7");
    }
}
