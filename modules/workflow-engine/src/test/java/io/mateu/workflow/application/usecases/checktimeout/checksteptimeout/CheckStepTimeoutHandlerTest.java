package io.mateu.workflow.application.usecases.checktimeout.checksteptimeout;

import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.domain.aggregates.*;
import io.mateu.workflow.support.RunsTheAction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CheckStepTimeoutHandlerTest {

    @Mock StepExecutionRepository stepExecutionRepository;
    @Mock LogMessageRepository logMessageRepository;
    @Mock ProcessLockService processLockService;
    @Mock WorkflowMetrics workflowMetrics;
    @Mock io.mateu.workflow.application.services.AutoRetryService autoRetryService;

    @InjectMocks CheckStepTimeoutHandler handler;

    private StepExecution pendingSeWithTimeout(long timeoutMillis, LocalDateTime startedAt) {
        Step step = new Step("s1", "wd-1", StepType.ACTION, "Step", null, null, null, null, false, "t", null, null, null, null, 0, null, null, null, null, timeoutMillis, 0, false, null, 0, null);
        return StepExecution.builder()
                .id("se-1").processId("p-1")
                .stepJson(JsonSerializer.toJson(step))
                .status(StepExecutionStatus.PENDING)
                .startedAt(startedAt)
                .build();
    }

    @Test
    void setsTimeoutStatusAndLogsWhenTimedOut() {
        var se = pendingSeWithTimeout(100, LocalDateTime.now().minusSeconds(60));
        when(stepExecutionRepository.findById("se-1")).thenReturn(Optional.of(se));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        handler.handle(new CheckStepTimeoutCommand("se-1"));

        ArgumentCaptor<StepExecution> captor = ArgumentCaptor.forClass(StepExecution.class);
        verify(stepExecutionRepository).save(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo(StepExecutionStatus.TIMEOUT);
        verify(logMessageRepository).save(any());
        verify(workflowMetrics).stepExecutionFinished(any(), eq(StepExecutionStatus.TIMEOUT), any());
        verify(processLockService).runExclusively(eq("p-1"), any());
        // Why it timed out is on record before the save runs the timeout's consequences (the process may end).
        var order = org.mockito.Mockito.inOrder(logMessageRepository, stepExecutionRepository);
        order.verify(logMessageRepository).save(any());
        order.verify(stepExecutionRepository).save(any());
    }

    @Test
    void skipsWhenLockNotAcquired() {
        var se = pendingSeWithTimeout(100, LocalDateTime.now().minusSeconds(60));
        when(stepExecutionRepository.findById("se-1")).thenReturn(Optional.of(se));
        when(processLockService.runExclusively(eq("p-1"), any())).thenReturn(false);

        handler.handle(new CheckStepTimeoutCommand("se-1"));

        verify(stepExecutionRepository, never()).save(any());
    }

    @Test
    void skipsWhenStepNotPendingOrRunning() {
        var se = pendingSeWithTimeout(100, LocalDateTime.now().minusSeconds(60))
                .withStatus(StepExecutionStatus.COMPLETED);
        when(stepExecutionRepository.findById("se-1")).thenReturn(Optional.of(se));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        handler.handle(new CheckStepTimeoutCommand("se-1"));

        verify(stepExecutionRepository, never()).save(any());
        verify(processLockService).runExclusively(eq("p-1"), any());
    }

    @Test
    void skipsWhenNotYetTimedOut() {
        var se = pendingSeWithTimeout(Long.MAX_VALUE, LocalDateTime.now());
        when(stepExecutionRepository.findById("se-1")).thenReturn(Optional.of(se));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        handler.handle(new CheckStepTimeoutCommand("se-1"));

        verify(stepExecutionRepository, never()).save(any());
        verify(processLockService).runExclusively(eq("p-1"), any());
    }

    @Test
    void skipsWhenTimeoutIsZero() {
        var se = pendingSeWithTimeout(0, LocalDateTime.now().minusSeconds(60));
        when(stepExecutionRepository.findById("se-1")).thenReturn(Optional.of(se));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        handler.handle(new CheckStepTimeoutCommand("se-1"));

        verify(stepExecutionRepository, never()).save(any());
        verify(processLockService).runExclusively(eq("p-1"), any());
    }

    @Test
    void aTimeoutWithRetriesLeftIsParkedForItsRetryInTheSameUpdate() {
        // Parked here, with the TIMEOUT, rather than later by the status-change handler: in between,
        // a sibling completing would have read the TIMEOUT as final and errored the process.
        var real = new CheckStepTimeoutHandler(stepExecutionRepository, logMessageRepository, processLockService,
                workflowMetrics, new io.mateu.workflow.application.services.AutoRetryService(
                        new io.mateu.workflow.application.services.BackoffPolicy(1000, 2.0, 60000, 0), workflowMetrics));
        Step step = new Step("s1", "wd-1", StepType.ACTION, "Step", null, null, null, null, false, "t", null, null, null, null, 0, null, null, null, null, 100, 2, false, null, 0, null);
        var se = StepExecution.builder()
                .id("se-1").processId("p-1").workflowDefinitionId("wd-1")
                .stepJson(JsonSerializer.toJson(step))
                .status(StepExecutionStatus.RUNNING)
                .startedAt(LocalDateTime.now().minusSeconds(60))
                .build();
        when(stepExecutionRepository.findById("se-1")).thenReturn(Optional.of(se));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        real.handle(new CheckStepTimeoutCommand("se-1"));

        ArgumentCaptor<StepExecution> captor = ArgumentCaptor.forClass(StepExecution.class);
        verify(stepExecutionRepository).save(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo(StepExecutionStatus.AWAITING_RETRY);
        assertThat(captor.getValue().getAttemptCount()).isEqualTo(1);
        verify(workflowMetrics).retryPerformed("wd-1", io.mateu.workflow.application.out.WorkflowMetrics.RetryTrigger.AUTO);
        // Still metered as the timeout it was.
        verify(workflowMetrics).stepExecutionFinished(any(), eq(StepExecutionStatus.TIMEOUT), any());
    }
}
