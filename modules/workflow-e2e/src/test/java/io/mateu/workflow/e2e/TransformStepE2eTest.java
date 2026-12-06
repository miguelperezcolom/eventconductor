package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.dtos.Variable;
import org.junit.jupiter.api.Test;

import static io.mateu.workflow.e2e.support.TestWorker.var;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end: a TRANSFORM step computes variables from the process with the function library, in the
 * step-over that reaches it — no worker, no dispatch — and what it writes is what the next step reads.
 */
class TransformStepE2eTest extends AbstractE2eTest {

    private static final String ITEMS = "[{\"sku\":\"A\",\"price\":120,\"qty\":2},"
            + "{\"sku\":\"B\",\"price\":9.5,\"qty\":2},{\"sku\":\"C\",\"price\":300,\"qty\":1}]";
    private static final String GUESTS = "[{\"name\":\"Ada\",\"country\":\"ES\"},{\"name\":\"Bo\",\"country\":\"FR\"},"
            + "{\"name\":\"Cy\",\"country\":\"ES\"}]";

    @Test
    void writesTheVariablesTheNextStepReads() {
        worker.on("fetch", TestWorker.succeed(var("items", ITEMS), var("guests", GUESTS),
                var("rawResponse", "{\"huge\":true}"), var("placedAt", "2026-12-06T09:30:00Z")));

        createProcess("transform-order", "transform-1", new Variable("orderId", "O-1"),
                new Variable("threshold", "100"));

        var process = process("transform-1");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(step("transform-1", "shape").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(variable(process, "total")).isEqualTo("559");
        assertThat(variable(process, "vipSkus")).isEqualTo("[\"A\",\"C\"]");
        assertThat(variable(process, "byCountry")).isEqualTo("[2,1]");
        assertThat(variable(process, "title")).isEqualTo("Order O-1 · 06 Dec 2026");
        assertThat(variable(process, "lines")).isEqualTo("3");
        assertThat(process.getVariables()).noneMatch(v -> v.name().equals("rawResponse"));
        assertThat(process.getReply().payload())
                .isEqualTo("{\"title\":\"Order O-1 · 06 Dec 2026\",\"total\":559,\"vip\":[\"A\",\"C\"],\"countries\":[\"ES\",\"FR\"]}");
        assertThat(logsOf("transform-1")).anyMatch(log -> log.contains("TRANSFORM step Prepare the summary wrote")
                && log.contains("removed rawResponse"));
    }

    @Test
    void aTransformAndAReplyAnswerWithoutAnyWorker() {
        createProcess("transform-fast-path", "transform-2", new Variable("checkIn", "2026-12-06"),
                new Variable("dates", "06,07,08"));

        var process = process("transform-2");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(process.getReply().payload()).isEqualTo("{\"nights\":3,\"checkOut\":\"2026-12-09\"}");
    }

    @Test
    void aValueThatRendersToNullFailsTheStepAndWritesNothing() {
        createProcess("transform-broken", "transform-3", new Variable("guestName", "Ada"));

        var process = process("transform-3");
        assertThat(step("transform-3", "shape").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.ERROR);
        assertThat(process.getVariables()).noneMatch(v -> v.name().equals("greeting"));
        assertThat(errorsOf("transform-3")).anyMatch(error -> error.contains("set.greeting rendered to null"));
    }

    private static String variable(io.mateu.workflow.domain.aggregates.Process process, String name) {
        return process.getVariables().stream().filter(v -> v.name().equals(name))
                .map(io.mateu.workflow.domain.aggregates.Variable::value).findFirst().orElse(null);
    }
}
