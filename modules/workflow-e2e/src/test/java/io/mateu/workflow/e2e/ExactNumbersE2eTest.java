package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.Definitions;
import io.mateu.workflow.e2e.support.ProcessesHttp;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** Numbers on their way through REST, TRANSFORM, input mappings, forEach and guards. */
class ExactNumbersE2eTest extends AbstractE2eTest {

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired ProcessOperationsService operations;

    private String run(String key, String step, Variable... variables) {
        Definitions.deploy(definitions, """
                id: %1$s-definition
                name: numbers
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: x, name: X, preconditionStepId: start, %2$s }
                  - { id: end, type: END, name: End, preconditionStepId: x }
                """.formatted(key, step));
        createProcess(key + "-definition", key, variables);
        return Definitions.variable(process(key), "out");
    }

    private String received(String name) {
        return worker.received().getLast().variables().stream().filter(v -> v.name().equals(name)).map(Variable::value)
                .findFirst().orElse(null);
    }

    // ── what the worker/process gets ─────────────────────────────────────────────

    @Test
    void controlShortDecimalsAndLongIntegersSurvive() throws Exception {
        assertThat(run("numbers-c1", "type: TRANSFORM, set: { out: '${sum(items, i -> i.price)}' }",
                new Variable("items", "[{\"price\":0.1},{\"price\":0.2}]"))).isEqualTo("0.3");
        run("numbers-c2", "type: ACTION, topic: t, input: { amount: '${b.id}' }", new Variable("b", "{\"id\":9007199254740993}"));
        assertThat(received("amount")).isEqualTo("9007199254740993");
    }

    /** "any other JSON value is stored as its JSON text" (reference/processes-rest-api). */
    @Test
    void aDecimalSentOverRestIsStoredAsSent() throws Exception {
        run("numbers-rest", "type: TRANSFORM, set: { out: ok }");
        var answer = ProcessesHttp.json(new ProcessesHttp(operations).start(
                "{\"definitionId\":\"numbers-rest-definition\",\"businessKey\":\"numbers-rest-2\",\"variables\":{\"amount\":1234567890123456.78}}"));
        assertThat(answer.at("/variables/amount").asText()).isEqualTo("1234567890123456.78");
    }

    /** "the sum — exact decimals" (guides/transforming-data), with the guide's own first expression. */
    @Test
    void theGuidesOrderTotalIsExact() {
        assertThat(run("numbers-total", "type: TRANSFORM, set: { out: '${sum(items, i -> i.price * i.qty)}' }",
                new Variable("items", "[{\"price\":1.10,\"qty\":3}]"))).isEqualTo("3.3");
    }

    @Test
    void aSumOfLargeAmountsIsExact() {
        assertThat(run("numbers-large", "type: TRANSFORM, set: { out: '${sum(items, i -> i.price)}' }",
                new Variable("items", "[{\"price\":1234567890123456.78},{\"price\":0.01}]"))).isEqualTo("1234567890123456.79");
    }

    /** "numbers and booleans as their text" (guides/step-inputs-and-outputs). */
    @Test
    void anInputMappingHandsAnAmountOverAsItsText() {
        run("numbers-input", "type: ACTION, topic: t, input: { amount: '${booking.total}' }",
                new Variable("booking", "{\"total\":12500000.50}"));
        assertThat(received("amount")).isIn("12500000.50", "12500000.5");
    }

    // ── comparing ids ───────────────────────────────────────────────────────────

    @Test
    void controlASmallIdMatchesItself() {
        assertThat(run("numbers-id0", "type: TRANSFORM, set: { out: '${count(lines, l -> l.orderId == orderId)}' }",
                new Variable("orderId", "4711"), new Variable("lines", "[{\"orderId\":4711},{\"orderId\":4712}]"))).isEqualTo("1");
    }

    @Test
    void a64BitIdMatchesItself() {
        assertThat(run("numbers-id1", "type: TRANSFORM, set: { out: '${count(lines, l -> l.orderId == orderId)}' }",
                new Variable("orderId", "1234567890123456789"),
                new Variable("lines", "[{\"orderId\":1234567890123456789},{\"orderId\":1234567890123456788}]"))).isEqualTo("1");
    }

    @Test
    void a64BitIdDoesNotMatchItsNeighbour() {
        assertThat(run("numbers-id2", "type: TRANSFORM, set: { out: '${count(lines, l -> l.orderId == orderId)}' }",
                new Variable("orderId", "9007199254740993"),
                new Variable("lines", "[{\"orderId\":9007199254740992}]"))).isEqualTo("0");
    }
}
