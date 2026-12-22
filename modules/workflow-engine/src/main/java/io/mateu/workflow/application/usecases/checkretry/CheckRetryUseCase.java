package io.mateu.workflow.application.usecases.checkretry;

import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessCommand;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.time.EngineClock;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.stream.Collectors;

/**
 * Wakes the steps of one process whose retry backoff has elapsed. The timeout scheduler found the
 * process (a due AWAITING_RETRY step) and fans out to here; this steps the process over once, releasing
 * each due retry back to CREATED on the way, which re-dispatches them.
 *
 * <p>Release and dispatch are stored together or not at all: nothing looks for a step released and never
 * started (it has no deadline, no outbox row, no event), so a database lost between the two left its
 * process RUNNING forever. A failure leaves the step AWAITING_RETRY and due, for the next deadline scan.
 *
 * <p>Idempotent and safe to redeliver: a step already released is no longer AWAITING_RETRY so it is not
 * found again, and step-over only dispatches steps whose preconditions still hold.
 */
@Service
@RequiredArgsConstructor
public class CheckRetryUseCase {

    final StepExecutionRepository stepExecutionRepository;
    final ProcessRepository processRepository;
    final StepOverProcessUseCase stepOverProcessUseCase;
    final ProcessLockService processLockService;

    public void handle(CheckRetryCommand command) {
        // Most checks find nothing to do any more; those need no lock.
        if (stepExecutionRepository.findDueRetriesByProcessId(command.processId(), EngineClock.now()).isEmpty()) {
            return;
        }
        ProcessLockService.runExclusivelyOrThrow(processLockService, command.processId(), () -> release(command));
    }

    private void release(CheckRetryCommand command) {
        // Read again: another node may have released them while this one waited for the process.
        var due = stepExecutionRepository.findDueRetriesByProcessId(command.processId(), EngineClock.now());
        // A paused process freezes its retry clocks, exactly like its timers and timeouts: nothing
        // is re-dispatched until it resumes. The resume moves the backoff wake forward by the pause
        // (StepExecution.withStartedAt), so the retry fires once the rest of its backoff elapses.
        if (due.isEmpty() || isPaused(command.processId())) {
            return;
        }
        stepOverProcessUseCase.handle(new StepOverProcessCommand(command.processId()),
                due.stream().map(StepExecution::getId).collect(Collectors.toSet()));
    }

    private boolean isPaused(String processId) {
        return processRepository.findById(processId)
                .map(process -> ProcessStatus.PAUSED.equals(process.getStatus()))
                .orElse(false);
    }
}
