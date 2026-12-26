package io.mateu.workflow.application.usecases.process.resume;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessCommand;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase;
import io.mateu.workflow.application.usecases.process.update.ProcessStepExecutionUpdateCommand;
import io.mateu.workflow.application.usecases.process.update.ProcessUpdateStepExecutionUpdateUseCase;
import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.MessageType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Resumes a PAUSED process. Before letting the flow move again, the clocks of every in-flight
 * step are shifted forward by the pause duration: {@code timerDueAt} and step timeouts both
 * derive from {@code startedAt}, so shifting it freezes TIMER due moments and timeout
 * deadlines for exactly as long as the process was paused — and a step waiting out its retry
 * backoff has its wake moved by the same amount. Then the process goes back to
 * RUNNING and the flow is driven forward (successors held during the pause start now,
 * deferred blocking errors engage, an already-finished flow completes).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ResumeProcessUseCase {

    final ProcessRepository processRepository;
    final StepExecutionRepository stepExecutionRepository;
    final LogMessageRepository logMessageRepository;
    final StepOverProcessUseCase stepOverProcessUseCase;
    final ProcessUpdateStepExecutionUpdateUseCase processUpdateStepExecutionUpdateUseCase;
    final ProcessLockService processLockService;

    /**
     * Engages what the pause held back. Not a constructor dependency, so hand-built use cases (tests)
     * still compile; absent, the flow is stepped over and the status recomputed, as before.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<ResumedProcessDriver> resumedProcessDriver;

    public void handle(ResumeProcessCommand command) {
        // Under the process lock, like every other writer of a running process. Unlocked, the
        // resume raced the relay delivering that process's events (a step completing during the
        // pause, the step-over it triggers) and lost on the optimistic version. It also makes the
        // PAUSED check, the clock shift and the status change one atomic unit: two resumes of the
        // same process can no longer both see PAUSED and shift every timer twice.
        // A lock that cannot be had is not dropped: the caller (an operator, the resume-requested
        // event) must learn that nothing happened, and an event must be redelivered.
        ProcessLockService.runExclusivelyOrThrow(processLockService, command.processId(), () -> doHandle(command));
    }

    /** Whether a process in {@code status} can be resumed: PAUSED only. Shared with the REST API. */
    public static boolean acceptsFrom(ProcessStatus status) {
        return ProcessStatus.PAUSED.equals(status);
    }

    private void doHandle(ResumeProcessCommand command) {
        var process = processRepository.findById(command.processId()).orElseThrow();
        if (stepExecutionRepository.findByProcess(process).stream().anyMatch(step ->
                step.getStatus() == io.mateu.workflow.domain.aggregates.StepExecutionStatus.REVIEW_REQUIRED)) {
            throw new IllegalStateException("Reconcile the agent invocation before resuming");
        }
        if (ProcessStatus.RUNNING.equals(process.getStatus())) {
            // Resumed already. Without a transaction that resume may have been cut short right after it said so:
            // asked for again, the flow is driven again, which changes nothing if it was driven then.
            drive(process.getId());
            return;
        }
        if (!acceptsFrom(process.getStatus())) {
            log.warn("Process {} cannot be resumed from status {} — ignoring",
                    process.getId(), process.getStatus());
            return;
        }

        var now = EngineClock.now();
        var pauseDuration = process.getPausedAt() == null
                ? Duration.ZERO
                : EngineClock.between(process.getPausedAt(), now);

        // Shift the in-flight step clocks BEFORE the process becomes RUNNING again, so a
        // concurrent scheduler scan cannot fire a timer/timeout in between with the stale
        // (pre-pause) startedAt.
        for (var stepExecution : stepExecutionRepository.findByProcess(process)) {
            if (!stepExecution.getStatus().isTerminal()) {
                var shifted = stepExecution.resumedAt(process.getPausedAt(), now);
                if (shifted != stepExecution) {
                    stepExecutionRepository.save(shifted);
                }
            }
        }

        // And the clock of every step group with a timeout, which is kept on the process: the steps of
        // the group still to start take their deadline from it.
        var resumed = process.withStatus(ProcessStatus.RUNNING).withPausedAt(null)
                .withVariables(io.mateu.workflow.domain.services.StepGroups.shiftedBy(pauseDuration, process.getVariables()));
        var operationId = processRepository.saveUnfinished(resumed, false);

        logMessageRepository.save(new LogMessage(
                UUID.randomUUID().toString(),
                EngineClock.now(),
                process.getId(),
                null,
                MessageType.Info.name(),
                "Process resumed after " + pauseDuration,
                "system"
        ));

        drive(process.getId());
        processRepository.operationFinished(process.getId(), operationId);
    }

    private void drive(String processId) {
        // Drive the flow forward: successors of steps that completed during the pause start
        // now, and the process status/completion is recomputed from its steps.
        // A failure that came in during the pause was only recorded: its group recovers, or its saga
        // starts rolling back, here.
        var driver = resumedProcessDriver == null ? null : resumedProcessDriver.getIfAvailable();
        if (driver != null) {
            driver.processResumed(processId);
            return;
        }
        stepOverProcessUseCase.handle(new StepOverProcessCommand(processId));
        processUpdateStepExecutionUpdateUseCase.handle(new ProcessStepExecutionUpdateCommand(processId));
    }
}
