package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.dtos.Variable;
import org.junit.jupiter.api.Test;

import static io.mateu.workflow.e2e.support.TestWorker.var;
import static org.assertj.core.api.Assertions.assertThat;

/** What a TRANSFORM writes and removes is persisted with the transition that ran it. */
class TransformStepJpaE2eTest extends AbstractJpaE2eTest {

    @Test
    void theWrittenAndRemovedVariablesArePersisted() {
        worker.on("fetch", TestWorker.succeed(
                var("items", "[{\"sku\":\"A\",\"price\":120,\"qty\":2},{\"sku\":\"B\",\"price\":10,\"qty\":1}]"),
                var("guests", "[{\"name\":\"Ada\",\"country\":\"ES\"}]"),
                var("rawResponse", "{\"huge\":true}"), var("placedAt", "2026-12-06T09:30:00Z")));

        createProcess("transform-order", "transform-jpa-1", new Variable("orderId", "O-9"),
                new Variable("threshold", "100"));
        awaitStatus("transform-jpa-1", ProcessStatus.COMPLETED);

        var process = process("transform-jpa-1");
        assertThat(process.getVariables()).anyMatch(v -> v.name().equals("total") && v.value().equals("250"));
        assertThat(process.getVariables()).anyMatch(v -> v.name().equals("vipSkus") && v.value().equals("[\"A\"]"));
        assertThat(process.getVariables()).noneMatch(v -> v.name().equals("rawResponse"));
        assertThat(process.getReply().payload()).contains("\"total\":250");
    }
}
