package io.mateu.workflow.domain.aggregates;

import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StepNamespaceTest {

    static Step step(String id, StepType type, String precondition) {
        return new Step(id, "wd-1", type, id, null, precondition, null, null, false, null, null, null,
                null, null, 0, null, null, null, null, 0, 0, false, null, 0, null);
    }

    static WorkflowDefinition definition(String namespace) {
        return new WorkflowDefinition("wd-1", "Approve", 1, null, false, 0, false, null, 0,
                List.of(step("start", StepType.START, null), step("approve", StepType.ACTION, "start").withTopic("approvals")))
                .withNamespace(namespace);
    }

    static Step approve(WorkflowDefinition definition) {
        return definition.steps().stream().filter(s -> s.id().equals("approve")).findFirst().orElseThrow();
    }

    @Test
    void theDefinitionsNamespaceIsCopiedOntoTheRuntimeStepAndNeverWrittenInAFile() {
        var definition = definition("billing");
        assertThat(definition.runtimeStep(approve(definition)).namespace()).isEqualTo("billing");
        assertThat(JsonSerializer.toJson(approve(definition))).doesNotContain("namespace");
        assertThat(definition("  ").namespace()).isNull();
    }

    @Test
    void everyTaskAStepSendsCarriesItsNamespace() {
        var definition = definition("billing");
        var se = StepExecution.create(definition.runtimeStep(approve(definition)), "p-1", 0);
        se.start(Process.builder().id("p-1").variables(List.of()).build());
        var task = se.popEvents().stream().filter(e -> e instanceof TaskExecutionRequested)
                .map(TaskExecutionRequested.class::cast).findFirst().orElseThrow();
        assertThat(task.namespace()).isEqualTo("billing");

        var global = definition(null);
        var plain = StepExecution.create(global.runtimeStep(approve(global)), "p-2", 0);
        plain.start(Process.builder().id("p-2").variables(List.of()).build());
        assertThat(plain.popEvents()).filteredOn(e -> e instanceof TaskExecutionRequested)
                .allMatch(e -> ((TaskExecutionRequested) e).namespace() == null);
    }
}
