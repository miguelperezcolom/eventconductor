package io.mateu.workflow.domain.aggregates;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class ProcessTest {

    @Test
    void shouldCreateProcess() {
        // given
        String processId = "process-1";
        WorkflowDefinition workflowDefinition = new WorkflowDefinition(
                "wd-1", "Test Workflow", 1, "Description",  false, 0, false, null, 0, List.of()
        );
        String businessKey = "BK-1";
        List<Variable> variables = List.of(new Variable("v1", "val1"));

        // when
        Process process = Process.create(processId, workflowDefinition, businessKey, variables);

        // then
        assertThat(process.getId()).isEqualTo(processId);
        assertThat(process.getName()).isEqualTo(workflowDefinition.name());
        assertThat(process.getWorkflowDefinitionId()).isEqualTo(workflowDefinition.id());
        assertThat(process.getBusinessKey()).isEqualTo(businessKey);
        assertThat(process.getVariables()).hasSize(1);
        assertThat(process.getVariables().get(0).name()).isEqualTo("v1");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.PENDING);
        assertThat(process.getCreated()).isNotNull();
    }

    @Test
    void shouldUpdateVariables() {
        // given
        Process process = Process.builder()
                .variables(new java.util.ArrayList<>(List.of(new Variable("v1", "val1"))))
                .build();

        // when
        process.updateVariables(List.of(new Variable("v1", "new-val"), new Variable("v2", "val2")));

        // then
        assertThat(process.getVariables()).hasSize(2);
        assertThat(process.getVariables()).containsExactlyInAnyOrder(
                new Variable("v1", "new-val"),
                new Variable("v2", "val2")
        );
    }

    /** A name reserved for the engine is not taken from what a process is started with. */
    @Test
    void aProcessDoesNotStartWithAVariableReservedForTheEngine() {
        var definition = new WorkflowDefinition("wd-1", "Test Workflow", 1, "Description", false, 0, false, null, 0, List.of());

        var process = Process.create("process-1", definition, "BK-1", List.of(new Variable("amount", "10"),
                new Variable("__task", "{\"assignee\":\"mallory\"}"), new Variable("__group.g.startedAt", "2020-01-01T00:00:00")));

        assertThat(process.getVariables()).containsExactly(new Variable("amount", "10"));
        assertThat(process.popEvents()).filteredOn(io.mateu.workflow.dtos.events.domain.ProcessCreated.class::isInstance)
                .singleElement().satisfies(created -> assertThat(
                        ((io.mateu.workflow.dtos.events.domain.ProcessCreated) created).variables())
                        .extracting(io.mateu.workflow.dtos.Variable::name).containsExactly("amount"));
    }

    /** Nor written or deleted by what it is given later: the engine's own bookkeeping stays the engine's. */
    @Test
    void aVariableReservedForTheEngineIsNeitherWrittenNorRemovedFromOutside() {
        var process = Process.builder().variables(new java.util.ArrayList<>(List.of(new Variable("v1", "val1"),
                new Variable("__group.g.startedAt", "2026-10-19T08:00:00")))).build();

        process.updateVariables(List.of(new Variable("v2", "val2"), new Variable("__escalations", "99"),
                new Variable("__group.g.startedAt", "2020-01-01T00:00:00")));
        process.removeVariables(List.of("v1", "__group.g.startedAt"));

        assertThat(process.getVariables()).containsExactlyInAnyOrder(new Variable("v2", "val2"),
                new Variable("__group.g.startedAt", "2026-10-19T08:00:00"));
    }
}
