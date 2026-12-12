package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.stream.Collectors;

import static io.mateu.workflow.e2e.support.TestWorker.var;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end: a step's {@code input} is all its worker (or child process) receives, and its {@code output}
 * is all that reaches the process — computed from what the step returned, in the same reference language as
 * every template.
 */
class StepIoMappingE2eTest extends AbstractE2eTest {

    private static final String BOOKING = "{\"total\":120,\"guest\":\"ada\",\"card\":\"4111\"}";

    @Test
    void theWorkerReceivesOnlyItsInputAndTheProcessKeepsOnlyTheOutput() {
        worker.on("charge", TestWorker.succeed(var("id", "CH-1"), var("amount", "120"), var("junk", "x")));

        createProcess("io-mapping-action", "io-1", new Variable("booking", BOOKING), new Variable("secret", "s3cr3t"));

        var process = process("io-1");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        var received = received("charge");
        assertThat(received).containsOnlyKeys("amount", "currency", "guest", "card", "literal");
        assertThat(received).containsEntry("amount", "120")
                .containsEntry("currency", "EUR")
                .containsEntry("guest", "ADA (io-1)")
                .containsEntry("card", "4111")
                .containsEntry("literal", "${not a reference}");
        assertThat(variable(process, "chargeId")).isEqualTo("CH-1");
        assertThat(variable(process, "doubled")).isEqualTo("240");
        assertThat(variable(process, "summary")).isEqualTo("{\"id\":\"CH-1\",\"by\":\"ada\"}");
        // Nothing the mapping did not name reaches the process; what it had stays.
        assertThat(process.getVariables()).noneMatch(v -> v.name().equals("junk") || v.name().equals("id")
                || v.name().equals("amount"));
        assertThat(variable(process, "booking")).isEqualTo(BOOKING);
        assertThat(variable(process, "secret")).isEqualTo("s3cr3t");
    }

    @Test
    void aChildProcessGetsOnlyItsInputAndHandsBackWhatTheOutputComputes() {
        worker.on("confirm", TestWorker.succeed(var("code", "77")));

        createProcess("io-mapping-child", "io-2", new Variable("rooms", "[{\"number\":\"101\"},{\"number\":\"102\"}]"),
                new Variable("guest", "Ada"));

        var process = process("io-2");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        var received = received("confirm");
        assertThat(received).containsEntry("roomNumber", "101");
        assertThat(received).doesNotContainKeys("rooms", "guest");
        assertThat(variable(process, "confirmation")).isEqualTo("CONF-77");
        assertThat(process.getVariables()).noneMatch(v -> v.name().equals("code") || v.name().equals("roomNumber"));
    }

    @Test
    void eachIterationReadsItsOwnItem() {
        worker.on("notify-room", TestWorker.succeed());

        createProcess("io-mapping-foreach", "io-3", new Variable("rooms", "[{\"number\":\"101\"},{\"number\":\"102\"}]"));

        assertThat(process("io-3").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(worker.received().stream().filter(r -> "notify-room".equals(r.stepId()))
                .map(r -> asMap(r).get("number"))).containsExactlyInAnyOrder("101", "102");
        assertThat(worker.received().stream().filter(r -> "notify-room".equals(r.stepId())))
                .allSatisfy(r -> assertThat(asMap(r)).containsOnlyKeys("number"));
    }

    @Test
    void anOutputThatCannotBeComputedFailsTheStepAndWritesNothing() {
        worker.on("fetch", TestWorker.succeed(var("other", "1")));

        createProcess("io-mapping-broken", "io-4");

        var process = process("io-4");
        assertThat(step("io-4", "fetch").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.ERROR);
        assertThat(process.getVariables()).noneMatch(v -> v.name().equals("price") || v.name().equals("other"));
        assertThat(errorsOf("io-4")).anyMatch(error -> error.contains("output 'price'"));
    }

    @Test
    void anInputThatRendersToNullFailsTheStepBeforeAnyWorkerSeesIt() {
        worker.on("fetch", TestWorker.succeed());

        createProcess("io-mapping-missing-input", "io-5", new Variable("bookingId", "B-1"));

        assertThat(step("io-5", "fetch").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(worker.invocationsOf("fetch")).isZero();
        assertThat(errorsOf("io-5")).anyMatch(error -> error.contains("input 'id' rendered to null"));
    }

    private Map<String, String> received(String stepId) {
        return worker.received().stream().filter(r -> stepId.equals(r.stepId())).findFirst()
                .map(StepIoMappingE2eTest::asMap).orElseThrow();
    }

    private static Map<String, String> asMap(TaskExecutionRequested request) {
        return request.variables().stream().collect(Collectors.toMap(Variable::name, v -> v.value() == null ? "" : v.value()));
    }

    private static String variable(io.mateu.workflow.domain.aggregates.Process process, String name) {
        return process.getVariables().stream().filter(v -> v.name().equals(name))
                .map(io.mateu.workflow.domain.aggregates.Variable::value).findFirst().orElse(null);
    }
}
