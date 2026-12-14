package io.mateu.workflow.application.usecases.stepexecution.update;

import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.Resource;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.infra.out.memory.InMemoryResourceRepository;
import io.mateu.workflow.input.TaskReportLimits;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A task's resource (2.50) lands on its process — and only a well-formed one, a bounded number of times. */
class RegisterTaskResourceUseCaseTest {

    StepExecutionRepository steps = mock(StepExecutionRepository.class);
    InMemoryResourceRepository resources = new InMemoryResourceRepository();
    RegisterTaskResourceUseCase useCase = new RegisterTaskResourceUseCase(steps, resources);

    RegisterTaskResourceUseCaseTest() {
        when(steps.findById(anyString())).thenReturn(Optional.empty());
        when(steps.findById("se-1")).thenReturn(Optional.of(StepExecution.builder().id("se-1").processId("p-1")
                .status(StepExecutionStatus.RUNNING).build()));
    }

    @Test
    void aResourceIsKeptOnTheProcessOfItsStep() {
        useCase.handle("se-1", "r-1", "link", " Receipt ", "https://pay.example.com/r/1");

        assertThat(resources.findByProcessId("p-1")).singleElement().satisfies(r -> {
            assertThat(r.getId()).isEqualTo("r-1");
            assertThat(r.getStepExecutionId()).isEqualTo("se-1");
            assertThat(r.getType()).isEqualTo("link");
            assertThat(r.getName()).isEqualTo("Receipt");
            assertThat(r.getUrl()).isEqualTo("https://pay.example.com/r/1");
            assertThat(r.getTimestamp()).isNotNull();
        });
    }

    @Test
    void aRedeliveredResourceIsStoredOnce() {
        useCase.handle("se-1", "r-1", "link", "Receipt", "https://pay.example.com/r/1");
        useCase.handle("se-1", "r-1", "link", "Receipt", "https://pay.example.com/r/1");

        assertThat(resources.findByProcessId("p-1")).hasSize(1);
    }

    @Test
    void anInvalidOrOrphanResourceIsDroppedNotFailed() {
        useCase.handle("se-1", "r-1", "link", "x", "javascript:alert(1)");
        useCase.handle("se-1", "r-2", "link", "", "https://e.com");
        useCase.handle("gone", "r-3", "link", "x", "https://e.com");

        assertThat(resources.findAll()).isEmpty();
    }

    @Test
    void aStepKeepsABoundedNumberOfResources() {
        for (int i = 0; i < TaskReportLimits.MAX_RESOURCES_PER_TASK + 3; i++) {
            useCase.handle("se-1", "r-" + i, null, "r" + i, "https://e.com/" + i);
        }

        assertThat(resources.findByProcessId("p-1")).hasSize(TaskReportLimits.MAX_RESOURCES_PER_TASK)
                .extracting(Resource::getType).containsOnly("link");
    }
}
