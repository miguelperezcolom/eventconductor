package io.mateu.workflow.application.usecases.stepexecution.update;

import io.mateu.workflow.application.services.MessageSubscriptionService;
import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.domain.aggregates.*;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.support.RunsTheAction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.dtos.MessageType;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UpdateStepExecutionUseCaseTest {

    @Mock StepExecutionRepository repository;
    @Mock LogMessageRepository logMessageRepository;
    @Mock ProcessRepository processRepository;
    @Mock ProcessLockService processLockService;
    @Mock WorkflowMetrics workflowMetrics;

    @Mock MessageSubscriptionService messageSubscriptionService;
    @Mock io.mateu.workflow.application.services.AutoRetryService autoRetryService;


    @InjectMocks UpdateStepExecutionUseCase useCase;

    private StepExecution stepExecution(String id, String processId) {
        return StepExecution.builder()
                .id(id).processId(processId)
                .status(StepExecutionStatus.PENDING).build();
    }

    private Process process(String id) {
        return Process.builder().id(id).variables(List.of()).status(ProcessStatus.RUNNING).build();
    }

    @Test
    void updatesStatusWhenLockAcquired() {
        var se = stepExecution("se-1", "p-1");
        var proc = process("p-1");
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(proc));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(), "", StepExecutionStatus.COMPLETED));

        verify(repository, times(2)).findById("se-1");
        verify(repository).save(any(StepExecution.class));
        verify(processRepository).save(any(Process.class));
        verify(logMessageRepository).save(any());
        verify(workflowMetrics).stepExecutionFinished(any(), eq(StepExecutionStatus.COMPLETED), any());
        // The variables just written may be what a sibling WAIT_FOR_MESSAGE correlates on;
        // its stored key only follows them if this call is here.
        verify(messageSubscriptionService).rearm(proc);
        verify(processLockService).runExclusively(eq("p-1"), any());
    }

    @Test
    void whatTheCallerSaidAboutTheFailureIsWhatTheProcessRecords() {
        // The command has carried a log line since forever and this dropped it, so a process that
        // failed recorded "Task status changed to ERROR" and nothing about why. In embedded mode
        // that line is the exception the engine caught on the worker's behalf, and without it the
        // only copy of the reason was the application's stdout.
        var se = stepExecution("se-1", "p-1");
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(process("p-1")));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(),
                "Worker threw ResourceAccessException: I/O error on POST (caused by ConnectException)",
                StepExecutionStatus.ERROR));

        var saved = ArgumentCaptor.forClass(LogMessage.class);
        verify(logMessageRepository).save(saved.capture());
        assertThat(saved.getValue().getMessage()).contains("ConnectException");
        // Typed by outcome, so it lands in the Errors tab and on the graph's hover card.
        assertThat(MessageType.isError(saved.getValue().getMessageType())).isTrue();
        assertThat(saved.getValue().getStepExecutionId()).isEqualTo("se-1");
    }

    @Test
    void aFailureWithNothingSaidAboutItStillGetsAnErrorLine() {
        var se = stepExecution("se-1", "p-1");
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(process("p-1")));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(), "  ", StepExecutionStatus.TIMEOUT));

        var saved = ArgumentCaptor.forClass(LogMessage.class);
        verify(logMessageRepository).save(saved.capture());
        assertThat(MessageType.isError(saved.getValue().getMessageType())).isTrue();
        assertThat(saved.getValue().getMessage()).contains("TIMEOUT");
    }

    @Test
    void aSuccessfulStepIsNotFiledAsAnError() {
        var se = stepExecution("se-1", "p-1");
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(process("p-1")));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(), "all good",
                StepExecutionStatus.COMPLETED));

        var saved = ArgumentCaptor.forClass(LogMessage.class);
        verify(logMessageRepository).save(saved.capture());
        assertThat(MessageType.isError(saved.getValue().getMessageType())).isFalse();
        assertThat(saved.getValue().getMessage()).isEqualTo("all good");
    }

    @Test
    void lockNotAcquiredThrowsRetryableRatherThanDroppingTheUpdate() {
        // A lock the queue never granted must not silently discard the worker's result — that would
        // leave the step PENDING/RUNNING forever. It throws a retryable failure so the event is
        // redelivered, and nothing is written in the meantime.
        var se = stepExecution("se-1", "p-1");
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processLockService.runExclusively(eq("p-1"), any())).thenReturn(false);

        var command = new UpdateStepExecutionCommand("se-1", List.of(), "", StepExecutionStatus.COMPLETED);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> useCase.handle(command))
                .isInstanceOf(io.mateu.workflow.application.out.ConcurrentProcessAccessException.class);

        verify(repository, never()).save(any());
        verify(processRepository, never()).save(any());
    }

    @Test
    void aStatusUpdateForAStepThatDoesNotExistIsPoison() {
        // A report for a step execution the engine has never heard of (a stale or forged event)
        // cannot succeed on any retry — it throws a typed poison exception so the delivery machinery
        // parks it rather than retrying it forever.
        when(repository.findById("no-such-step")).thenReturn(Optional.empty());

        var command = new UpdateStepExecutionCommand("no-such-step", List.of(), "", StepExecutionStatus.COMPLETED);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> useCase.handle(command))
                .isInstanceOf(io.mateu.workflow.application.out.UnknownStepExecutionException.class);

        verify(processLockService, never()).runExclusively(any(), any());
    }

    @Test
    void aLateReplysModelUsageIsStillRecordedButNothingElseOfItApplies() {
        // The step already timed out: the answer is dropped, but the tokens it cost were spent.
        var se = StepExecution.builder().id("se-1").processId("p-1").status(StepExecutionStatus.TIMEOUT)
                .dispatchCount(2).build();
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());
        var ledger = org.mockito.Mockito.mock(io.mateu.workflow.application.aiusage.AiUsageService.class);
        useCase.setAiUsageService(ledger);

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(new Variable("__usage", "{\"inputTokens\":7}"),
                new Variable("k", "v")), "", StepExecutionStatus.COMPLETED));

        verify(ledger).record(eq(se), eq(2), eq("COMPLETED"), any());
        verify(processRepository, never()).save(any(Process.class));
    }

    @Test
    void theUsageNeverReachesTheProcessAsAVariable() {
        var se = stepExecution("se-1", "p-1");
        var proc = process("p-1");
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(proc));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(new Variable("__usage", "{\"inputTokens\":7}"),
                new Variable("k", "v")), "", StepExecutionStatus.COMPLETED));

        var saved = org.mockito.ArgumentCaptor.forClass(Process.class);
        verify(processRepository).save(saved.capture());
        org.assertj.core.api.Assertions.assertThat(saved.getValue().getVariables()).extracting(Variable::name)
                .containsExactly("k");
    }

    @Test
    void updatesProcessVariablesFromCommand() {
        var se = stepExecution("se-1", "p-1");
        var proc = process("p-1");
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(proc));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        var newVars = List.of(new Variable("k", "v"));
        useCase.handle(new UpdateStepExecutionCommand("se-1", newVars, "", StepExecutionStatus.RUNNING));

        verify(processRepository).save(any(Process.class));
        // RUNNING is not a final outcome — no step-execution metric yet.
        verify(workflowMetrics, never()).stepExecutionFinished(any(), any(), any());
    }

    // --- A failure with retries left is parked in the same locked update that records it ---

    private UpdateStepExecutionUseCase withRealRetries() {
        return new UpdateStepExecutionUseCase(repository, logMessageRepository, processRepository, processLockService,
                messageSubscriptionService, workflowMetrics, new io.mateu.workflow.application.services.AutoRetryService(
                        new io.mateu.workflow.application.services.BackoffPolicy(1000, 2.0, 60000, 0), workflowMetrics));
    }

    private StepExecution runningWithRetries(int attemptCount, int retries) {
        Step step = new Step("s1", "wd-1", StepType.ACTION, "Step", null, null, null, null, false, "t", null, null,
                null, null, 0, null, null, null, null, 0, retries, false, null, 0, null);
        return StepExecution.builder()
                .id("se-1").processId("p-1").workflowDefinitionId("wd-1")
                .stepJson(io.mateu.core.infra.JsonSerializer.toJson(step))
                .attemptCount(attemptCount)
                .status(StepExecutionStatus.RUNNING).build();
    }

    @Test
    void anErrorWithRetriesLeftIsNeverPersistedAsAFinalError() {
        // Before, the ERROR was committed here and parked later by the status-change handler; a
        // sibling branch completing in between read it as final, errored the process and started
        // compensating while the retry was still coming.
        var se = runningWithRetries(0, 2);
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(process("p-1")));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());
        var saved = new java.util.ArrayList<StepExecutionStatus>();
        when(repository.save(any())).thenAnswer(invocation -> {
            saved.add(invocation.getArgument(0, StepExecution.class).getStatus());
            return "se-1";
        });

        withRealRetries().handle(new UpdateStepExecutionCommand("se-1", List.of(), "boom", StepExecutionStatus.ERROR));

        assertThat(saved).containsExactly(StepExecutionStatus.AWAITING_RETRY);
        assertThat(se.getAttemptCount()).isEqualTo(1);
        verify(workflowMetrics).retryPerformed("wd-1", WorkflowMetrics.RetryTrigger.AUTO);
        // Still metered and logged as the failure it was.
        verify(workflowMetrics).stepExecutionFinished(any(), eq(StepExecutionStatus.ERROR), any());
    }

    @Test
    void anErrorWithNoRetriesLeftIsFinal() {
        var se = runningWithRetries(2, 2);
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(process("p-1")));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        withRealRetries().handle(new UpdateStepExecutionCommand("se-1", List.of(), "boom", StepExecutionStatus.ERROR));

        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        verify(workflowMetrics, never()).retryPerformed(any(), any());
    }

    @Test
    void aNonRetryableErrorIsFinalEvenWithRetriesLeft() {
        var se = runningWithRetries(0, 2);
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(process("p-1")));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        withRealRetries().handle(new UpdateStepExecutionCommand("se-1", List.of(), "bad request",
                StepExecutionStatus.ERROR, true));

        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        verify(workflowMetrics, never()).retryPerformed(any(), any());
    }

    @Test
    void aReportForAStepAwaitingItsRetryIsIgnored() {
        // No attempt is running while the step waits out its backoff: a report now is the failure
        // that parked it, redelivered, and applying it would burn a second attempt.
        var se = runningWithRetries(0, 3);
        se.scheduleRetry(java.time.Duration.ofSeconds(1));
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        withRealRetries().handle(new UpdateStepExecutionCommand("se-1", List.of(), "boom", StepExecutionStatus.ERROR));

        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.AWAITING_RETRY);
        assertThat(se.getAttemptCount()).isEqualTo(1);
        verify(repository, never()).save(any());
    }

    @Test
    void aReplyFromAnAbandonedAttemptIsDropped() {
        // Restarted (or retried after a timeout) under the same step execution id: the worker of
        // the first dispatch answers late, carrying attempt 1, while the step is on its second.
        var se = StepExecution.builder().id("se-1").processId("p-1")
                .status(StepExecutionStatus.PENDING).dispatchCount(2).build();
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(), "", StepExecutionStatus.COMPLETED, false, 1));

        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.PENDING);
        verify(repository, never()).save(any());
        verify(processRepository, never()).save(any());
    }

    @Test
    void aReplyForTheCurrentAttemptOrWithoutOneIsApplied() {
        for (var attempt : new Integer[]{2, null}) {
            var se = StepExecution.builder().id("se-1").processId("p-1")
                    .status(StepExecutionStatus.PENDING).dispatchCount(2).build();
            when(repository.findById("se-1")).thenReturn(Optional.of(se));
            when(processRepository.findById("p-1")).thenReturn(Optional.of(process("p-1")));
            when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

            useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(), "", StepExecutionStatus.COMPLETED, false, attempt));

            assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        }
    }

    /**
     * A report says what became of a task. CREATED and PENDING are the engine's own states — applied as
     * reported, CREATED had the step dispatched again on every report — and CANCELLED, from anything but
     * an agent's invocation, ended the step with nothing after it and the process completed around it.
     */
    @Test
    void aStatusNoTaskIsReportedInIsIgnored() {
        for (var reported : new StepExecutionStatus[]{StepExecutionStatus.CREATED, StepExecutionStatus.PENDING,
                StepExecutionStatus.AWAITING_RETRY, StepExecutionStatus.WAITING_ON_LOCK, StepExecutionStatus.CANCELLED}) {
            var se = StepExecution.builder().id("se-1").processId("p-1")
                    .status(StepExecutionStatus.RUNNING).dispatchCount(1).build();
            when(repository.findById("se-1")).thenReturn(Optional.of(se));
            when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

            useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(), "", reported));

            assertThat(se.getStatus()).as("reported %s", reported).isEqualTo(StepExecutionStatus.RUNNING);
        }
        verify(repository, never()).save(any());
        verify(processRepository, never()).save(any());
    }

    /** Its turn has not come: there is no task a report could be the outcome of. */
    @Test
    void aReportForAStepThatWasNeverDispatchedIsIgnored() {
        for (var reported : new StepExecutionStatus[]{StepExecutionStatus.COMPLETED, StepExecutionStatus.ERROR,
                StepExecutionStatus.RUNNING}) {
            var se = StepExecution.builder().id("se-1").processId("p-1").status(StepExecutionStatus.CREATED).build();
            when(repository.findById("se-1")).thenReturn(Optional.of(se));
            when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

            useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(), "", reported));

            assertThat(se.getStatus()).as("reported %s", reported).isEqualTo(StepExecutionStatus.CREATED);
        }
        verify(repository, never()).save(any());
        verify(processRepository, never()).save(any());
    }

    /** An agent's invocation is the one thing that reports a review and a cancellation. */
    @Test
    void anAgentsInvocationMayStillReportAReviewAndACancellation() {
        var agent = StepExecution.builder().id("se-1").processId("p-1").status(StepExecutionStatus.RUNNING)
                .invocationId("inv-1").build();
        var task = StepExecution.builder().id("se-2").processId("p-1").status(StepExecutionStatus.RUNNING).build();

        assertThat(UpdateStepExecutionUseCase.isReportable(StepExecutionStatus.REVIEW_REQUIRED, agent)).isTrue();
        assertThat(UpdateStepExecutionUseCase.isReportable(StepExecutionStatus.CANCELLED, agent)).isTrue();
        assertThat(UpdateStepExecutionUseCase.isReportable(StepExecutionStatus.CANCELLED, task)).isFalse();
        assertThat(UpdateStepExecutionUseCase.isReportable(StepExecutionStatus.TIMEOUT, task)).isTrue();
        assertThat(UpdateStepExecutionUseCase.isReportable(null, task)).isFalse();
    }

    // --- 2.49: a RUNNING report that names its worker records the holder ---

    @Test
    void aRunningReportNamingItsWorkerRecordsTheHolderAndARedeliveryReplacesIt() {
        var se = StepExecution.builder().id("se-1").processId("p-1").status(StepExecutionStatus.PENDING)
                .dispatchCount(2).build();
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(process("p-1")));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(), "Running on worker py-1",
                StepExecutionStatus.RUNNING, false, 2, null, false, null, "py-1"));
        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.RUNNING);
        assertThat(se.getWorkerId()).isEqualTo("py-1");

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(), "Running on worker py-2",
                StepExecutionStatus.RUNNING, false, 2, null, false, null, "py-2"));
        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.RUNNING);
        assertThat(se.getWorkerId()).isEqualTo("py-2");

        var saved = ArgumentCaptor.forClass(LogMessage.class);
        verify(logMessageRepository, times(2)).save(saved.capture());
        assertThat(saved.getAllValues()).extracting(LogMessage::getMessage)
                .containsExactly("Running on worker py-1", "Running on worker py-2");
        verify(workflowMetrics, never()).stepExecutionFinished(any(), any(), any());
    }

    @Test
    void aRunningReportForAReplacedAttemptOrAFinishedStepChangesNothing() {
        var replaced = StepExecution.builder().id("se-1").processId("p-1").status(StepExecutionStatus.PENDING)
                .dispatchCount(3).build();
        var finished = StepExecution.builder().id("se-2").processId("p-1").status(StepExecutionStatus.COMPLETED)
                .workerId("py-1").dispatchCount(1).build();
        when(repository.findById("se-1")).thenReturn(Optional.of(replaced));
        when(repository.findById("se-2")).thenReturn(Optional.of(finished));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(), "", StepExecutionStatus.RUNNING, false, 2,
                null, false, null, "py-9"));
        useCase.handle(new UpdateStepExecutionCommand("se-2", List.of(), "", StepExecutionStatus.RUNNING, false, 1,
                null, false, null, "py-9"));

        assertThat(replaced.getStatus()).isEqualTo(StepExecutionStatus.PENDING);
        assertThat(replaced.getWorkerId()).isNull();
        assertThat(finished.getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(finished.getWorkerId()).isEqualTo("py-1");
        verify(repository, never()).save(any());
    }

    @Test
    void aCompletionKeepsTheHolderWhoRanIt() {
        var se = StepExecution.builder().id("se-1").processId("p-1").status(StepExecutionStatus.RUNNING)
                .workerId("py-2").build();
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(process("p-1")));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(), "", StepExecutionStatus.COMPLETED));

        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(se.getWorkerId()).isEqualTo("py-2");
    }

    // --- variables a task reports while it runs (2.50) ---

    private StepExecution runningAction(java.util.Map<String, String> output) {
        Step step = new Step("s1", "wd-1", StepType.ACTION, "Step", null, null, null, null, false, "t", null, null,
                null, null, 0, null, null, null, null, 0, 0, false, null, 0, null).withOutput(output);
        return StepExecution.builder()
                .id("se-1").processId("p-1").workflowDefinitionId("wd-1").stepId("s1")
                .stepJson(io.mateu.core.infra.JsonSerializer.toJson(step))
                .status(StepExecutionStatus.RUNNING).build();
    }

    @Test
    void variablesReportedWhileRunningReachTheProcessAndSaySoInTheLog() {
        var se = runningAction(null);
        var proc = process("p-1");
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(proc));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(new Variable("progress", "50")), "",
                StepExecutionStatus.RUNNING));

        var saved = ArgumentCaptor.forClass(Process.class);
        verify(processRepository).save(saved.capture());
        assertThat(saved.getValue().getVariables()).contains(new Variable("progress", "50"));
        var line = ArgumentCaptor.forClass(LogMessage.class);
        verify(logMessageRepository).save(line.capture());
        assertThat(line.getValue().getMessage()).isEqualTo("Task reported variables [progress] while running");
        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.RUNNING);
    }

    @Test
    void variablesReportedWhileRunningAreNotAppliedWhenTheStepMapsItsOutput() {
        var se = runningAction(java.util.Map.of("chargeId", "id"));
        var proc = process("p-1");
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processRepository.findById("p-1")).thenReturn(Optional.of(proc));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        useCase.handle(new UpdateStepExecutionCommand("se-1", List.of(new Variable("progress", "50")), "",
                StepExecutionStatus.RUNNING));

        assertThat(proc.getVariables()).doesNotContain(new Variable("progress", "50"));
        var lines = ArgumentCaptor.forClass(LogMessage.class);
        verify(logMessageRepository, atLeastOnce()).save(lines.capture());
        assertThat(lines.getAllValues()).anySatisfy(line -> {
            assertThat(line.getMessageType()).isEqualTo(MessageType.Warning.name());
            assertThat(line.getMessage()).contains("[progress]").contains("output mapping");
        });
        assertThat(lines.getAllValues()).noneSatisfy(line -> assertThat(MessageType.isError(line.getMessageType())).isTrue());
    }

    // --- a forms engine answers only USER_TASK steps (2.56.1) ---

    private static StepExecution waiting(StepType type) {
        Step step = new Step("s1", "wd-1", type, "Step", null, null, null, null, false, "t", null, null,
                null, null, 0, null, null, null, null, 0, 0, false, null, 0, null);
        return StepExecution.builder()
                .id("se-1").processId("p-1").workflowDefinitionId("wd-1").stepId("s1")
                .stepJson(io.mateu.core.infra.JsonSerializer.toJson(step))
                .status(StepExecutionStatus.RUNNING).build();
    }

    private static UpdateStepExecutionCommand answer(String workerId) {
        return new UpdateStepExecutionCommand("se-1", List.of(), null, StepExecutionStatus.COMPLETED, false, 1, null,
                false, null, workerId, "user:carol");
    }

    @Test
    void theFormsEnginesAnswerIsTakenForAUserTaskOnly() {
        var forms = io.mateu.workflow.dtos.events.integration.TaskStatusChanged.FORMS_ENGINE;
        assertThat(UpdateStepExecutionUseCase.isFormsAnswerForAnotherKindOfStep(answer(forms), waiting(StepType.USER_TASK)))
                .isFalse();
        assertThat(UpdateStepExecutionUseCase.isFormsAnswerForAnotherKindOfStep(answer(forms), waiting(StepType.ACTION)))
                .isTrue();
        assertThat(UpdateStepExecutionUseCase.isFormsAnswerForAnotherKindOfStep(answer(forms), waiting(StepType.RULE)))
                .isTrue();
        // Any other worker's answer is not this rule's business.
        assertThat(UpdateStepExecutionUseCase.isFormsAnswerForAnotherKindOfStep(answer(null), waiting(StepType.ACTION)))
                .isFalse();
        assertThat(UpdateStepExecutionUseCase.isFormsAnswerForAnotherKindOfStep(answer("worker-7"), waiting(StepType.ACTION)))
                .isFalse();
    }

    @Test
    void aFormsAnswerForAnActionStepChangesNothing() {
        var se = waiting(StepType.ACTION);
        when(repository.findById("se-1")).thenReturn(Optional.of(se));
        when(processLockService.runExclusively(eq("p-1"), any())).thenAnswer(RunsTheAction.granted());

        useCase.handleReply(answer(io.mateu.workflow.dtos.events.integration.TaskStatusChanged.FORMS_ENGINE), "p-1");

        assertThat(se.getStatus()).isEqualTo(StepExecutionStatus.RUNNING);
        org.mockito.Mockito.verify(repository, org.mockito.Mockito.never()).save(any());
    }
}
