package io.mateu.workflow.application.usecases.process.create;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.domain.aggregates.*;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntityRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CreateProcessUseCaseTest {

    @Mock
    OutboxMessageEntityRepository outboxMessageEntityRepository;
    @Mock
    ProcessRepository processRepository;
    @Mock
    WorkflowDefinitionRepository workflowDefinitionRepository;
    @Mock
    StepExecutionRepository stepExecutionRepository;
    @Mock
    WorkflowMetrics workflowMetrics;

    @Mock
    io.mateu.workflow.application.out.ProcessLockService processLockService;

    @InjectMocks
    CreateProcessUseCase createProcessUseCase;

    /** The lock is always free here: the child's creation runs under its parent's. */
    @org.junit.jupiter.api.BeforeEach
    void theLockIsFree() {
        org.mockito.Mockito.lenient().when(processLockService.runExclusively(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
            invocation.<Runnable>getArgument(1).run();
            return true;
        });
    }

    @Test
    void shouldCreateProcess() {
        // given
        String workflowDefinitionId = "wd-1";
        Step step = new Step("step-1", workflowDefinitionId, StepType.ACTION, "Step 1", "Desc", null, null, null, false, "topic", null, null, null, null, 0, null, null, null, null, 0, 0, false, null, 0, null);
        WorkflowDefinition workflowDefinition = new WorkflowDefinition(
                workflowDefinitionId, "Test Workflow", 1, "Description",  false, 0, false, null, 0, List.of(step)
        );

        CreateProcessCommand command = new CreateProcessCommand(
                "process-1",
                workflowDefinitionId,
                "BK-1",
                List.of(new Variable("v1", "val1"))
        , null);

        when(workflowDefinitionRepository.findById(workflowDefinitionId)).thenReturn(Optional.of(workflowDefinition));

        // when
        createProcessUseCase.handle(command);

        // then
        verify(workflowDefinitionRepository).findById(workflowDefinitionId);
        verify(stepExecutionRepository, times(1)).save(any(StepExecution.class));
        verify(processRepository).save(any(io.mateu.workflow.domain.aggregates.Process.class));
        verify(workflowMetrics).processStarted(workflowDefinitionId);
    }

    @Test
    void aCreationForAWorkflowDefinitionThatDoesNotExistIsPoison() {
        // A creation naming a definition the engine has never loaded cannot succeed on any retry
        // (the definition is not going to appear). It throws a typed poison exception so the
        // delivery machinery parks it rather than retrying it forever — the previously untested path.
        String missing = "no-such-definition";
        when(workflowDefinitionRepository.findById(missing)).thenReturn(Optional.empty());

        CreateProcessCommand command = new CreateProcessCommand(
                "process-1", missing, "BK-1", List.of(), null);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> createProcessUseCase.handle(command))
                .isInstanceOf(io.mateu.workflow.application.out.UnknownWorkflowDefinitionException.class);

        verify(processRepository, never()).save(any());
        verify(stepExecutionRepository, never()).save(any());
    }

    @Test
    void shouldCreateProcessBornPausedWhenTheDefinitionIsPaused() {
        // given
        String workflowDefinitionId = "wd-1";
        Step step = new Step("step-1", workflowDefinitionId, StepType.ACTION, "Step 1", "Desc", null, null, null, false, "topic", null, null, null, null, 0, null, null, null, null, 0, 0, false, null, 0, null);
        WorkflowDefinition workflowDefinition = new WorkflowDefinition(
                workflowDefinitionId, "Test Workflow", 1, "Description",  false, 0, false, null, 0, List.of(step), true, false, false
        );

        CreateProcessCommand command = new CreateProcessCommand(
                "process-1",
                workflowDefinitionId,
                "BK-1",
                List.of(new Variable("v1", "val1"))
        , null);

        when(workflowDefinitionRepository.findById(workflowDefinitionId)).thenReturn(Optional.of(workflowDefinition));

        // when
        createProcessUseCase.handle(command);

        // then: creation is still accepted, but the process is born PAUSED with pausedAt set...
        var captor = org.mockito.ArgumentCaptor.forClass(io.mateu.workflow.domain.aggregates.Process.class);
        verify(processRepository).save(captor.capture());
        var saved = captor.getValue();
        org.assertj.core.api.Assertions.assertThat(saved.getStatus()).isEqualTo(ProcessStatus.PAUSED);
        org.assertj.core.api.Assertions.assertThat(saved.getPausedAt()).isNotNull();
        // ...steps are created as usual...
        verify(stepExecutionRepository, times(1)).save(any(StepExecution.class));
        // ...and the ProcessCreated event survives the paused copy, so the (gated)
        // creation pipeline still runs.
        org.assertj.core.api.Assertions.assertThat(saved.popEvents())
                .anyMatch(event -> event instanceof io.mateu.workflow.dtos.events.domain.ProcessCreated);
    }
    // --- the children of a PROCESS step -------------------------------------------------------

    private WorkflowDefinition childDefinition() {
        Step step = new Step("step-1", "wd-child", StepType.ACTION, "Step 1", "Desc", null, null, null, false, "topic", null, null, null, null, 0, null, null, null, null, 0, 0, false, null, 0, null);
        return new WorkflowDefinition("wd-child", "Child", 1, "Description", false, 0, false, null, 0, List.of(step));
    }

    private CreateProcessCommand childCreation() {
        return new CreateProcessCommand(null, "wd-child", "parent:pse-1", List.of(), "pse-1");
    }

    private io.mateu.workflow.domain.aggregates.Process child(String key, ProcessStatus status) {
        return io.mateu.workflow.domain.aggregates.Process.builder().id("child-" + key).businessKey(key)
                .parentStepExecutionId("pse-1").status(status).variables(List.of()).build();
    }

    private void parentStepIs(StepExecutionStatus status) {
        when(stepExecutionRepository.findById("pse-1")).thenReturn(Optional.of(
                StepExecution.builder().id("pse-1").processId("p-parent").status(status).build()));
    }

    private String createdKey() {
        var saved = org.mockito.ArgumentCaptor.forClass(io.mateu.workflow.domain.aggregates.Process.class);
        verify(processRepository).save(saved.capture());
        return saved.getValue().getBusinessKey();
    }

    @Test
    void aPROCESSStepsFirstChildTakesTheBaseKey() {
        createProcessUseCase.maxProcessDepth = 20;
        when(workflowDefinitionRepository.findById("wd-child")).thenReturn(Optional.of(childDefinition()));

        createProcessUseCase.handle(childCreation());

        org.assertj.core.api.Assertions.assertThat(createdKey()).isEqualTo("parent:pse-1");
    }

    @Test
    void aChildStillInFlightIsNotStartedTwice() {
        // A redelivered creation, or a retry after a timeout: either way it re-attaches.
        when(processRepository.findByBusinessKey("parent:pse-1"))
                .thenReturn(Optional.of(child("parent:pse-1", ProcessStatus.RUNNING)));

        createProcessUseCase.handle(childCreation());

        verify(processRepository, never()).save(any());
    }

    @Test
    void aWaitingStepWhoseChildrenAllFinishedRunsTheChildAgainUnderTheNextKey() {
        createProcessUseCase.maxProcessDepth = 20;
        when(processRepository.findByBusinessKey("parent:pse-1"))
                .thenReturn(Optional.of(child("parent:pse-1", ProcessStatus.ERROR)));
        when(processRepository.findByBusinessKey("parent:pse-1#2"))
                .thenReturn(Optional.of(child("parent:pse-1#2", ProcessStatus.CANCELLED)));
        when(processRepository.findByBusinessKey("parent:pse-1#3")).thenReturn(Optional.empty());
        parentStepIs(StepExecutionStatus.PENDING);
        when(workflowDefinitionRepository.findById("wd-child")).thenReturn(Optional.of(childDefinition()));

        createProcessUseCase.handle(childCreation());

        org.assertj.core.api.Assertions.assertThat(createdKey()).isEqualTo("parent:pse-1#3");
    }

    @Test
    void aStaleCreationForAStepThatIsNoLongerWaitingStartsNothing() {
        when(processRepository.findByBusinessKey("parent:pse-1"))
                .thenReturn(Optional.of(child("parent:pse-1", ProcessStatus.COMPLETED)));
        when(processRepository.findByBusinessKey("parent:pse-1#2")).thenReturn(Optional.empty());
        parentStepIs(StepExecutionStatus.COMPLETED);

        createProcessUseCase.handle(childCreation());

        verify(processRepository, never()).save(any());
    }

    @Test
    void aFirstChildIsNotStartedForAStepThatAlreadyLeftItsWait() {
        // The parent was cancelled before the creation its PROCESS step asked for was handled.
        when(processRepository.findByBusinessKey("parent:pse-1")).thenReturn(Optional.empty());
        parentStepIs(StepExecutionStatus.CANCELLED);

        createProcessUseCase.handle(childCreation());

        verify(processRepository, never()).save(any());
    }

    @Test
    void aChildIsStartedUnderItsParentsLock() {
        // What makes "the step still waits" and "the child exists" one unit against a cancel of the parent.
        createProcessUseCase.maxProcessDepth = 20;
        parentStepIs(StepExecutionStatus.PENDING);
        when(workflowDefinitionRepository.findById("wd-child")).thenReturn(Optional.of(childDefinition()));
        org.mockito.Mockito.when(processLockService.runExclusively(org.mockito.ArgumentMatchers.eq("p-parent"),
                any())).thenAnswer(invocation -> {
            verify(processRepository, never()).save(any());
            invocation.<Runnable>getArgument(1).run();
            return true;
        });

        createProcessUseCase.handle(childCreation());

        verify(processLockService).runExclusively(org.mockito.ArgumentMatchers.eq("p-parent"), any());
        org.assertj.core.api.Assertions.assertThat(createdKey()).isEqualTo("parent:pse-1");
    }

    @Test
    void aFailedChildThatIsStillRollingBackIsNotReplaced() {
        var failed = child("parent:pse-1", ProcessStatus.ERROR);
        when(processRepository.findByBusinessKey("parent:pse-1")).thenReturn(Optional.of(failed));
        when(processRepository.findByBusinessKey("parent:pse-1#2")).thenReturn(Optional.empty());
        parentStepIs(StepExecutionStatus.PENDING);
        when(stepExecutionRepository.findByProcess(failed)).thenReturn(List.of(
                childStep("hold", StepExecutionStatus.COMPLETED, true, "release", 1),
                childStep("work", StepExecutionStatus.ERROR, false, null, 2),
                childStep("release", StepExecutionStatus.PENDING, false, null, 3)));

        createProcessUseCase.handle(childCreation());

        verify(processRepository, never()).save(any());
    }

    @Test
    void aChildWhoseWorkflowDefinitionDoesNotExistFailsTheStepThatAskedForIt() {
        // Not poison to park: the step would wait for ever on a child that will never exist.
        createProcessUseCase.maxProcessDepth = 20;
        parentStepIs(StepExecutionStatus.PENDING);
        when(workflowDefinitionRepository.findById("wd-child")).thenReturn(Optional.empty());
        var update = org.mockito.Mockito.mock(
                io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase.class);
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase>
                provider = org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        when(provider.getObject()).thenReturn(update);
        org.springframework.test.util.ReflectionTestUtils.setField(createProcessUseCase, "updateStepExecutionUseCase", provider);

        createProcessUseCase.handle(childCreation());

        var failure = org.mockito.ArgumentCaptor.forClass(
                io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand.class);
        verify(update).handle(failure.capture());
        org.assertj.core.api.Assertions.assertThat(failure.getValue().stepId()).isEqualTo("pse-1");
        org.assertj.core.api.Assertions.assertThat(failure.getValue().status()).isEqualTo(StepExecutionStatus.ERROR);
        org.assertj.core.api.Assertions.assertThat(failure.getValue().nonRetryable()).isTrue();
        org.assertj.core.api.Assertions.assertThat(failure.getValue().log()).contains("wd-child").contains("does not exist");
        verify(processRepository, never()).save(any());
    }

    private StepExecution childStep(String id, StepExecutionStatus status, boolean compensable,
                                    String compensationStepId, int order) {
        var step = new Step(id, "wd-child", StepType.ACTION, id, null, null, null, null, false, "topic",
                null, null, null, null, 0, null, null, null, null, 0, 0, compensable, compensationStepId, 0, null);
        return StepExecution.builder().id("cse-" + id).processId("child-parent:pse-1").workflowDefinitionId("wd-child")
                .stepId(id).stepJson(io.mateu.core.infra.JsonSerializer.toJson(step)).status(status).order(order)
                .variables(List.of()).build();
    }
}
