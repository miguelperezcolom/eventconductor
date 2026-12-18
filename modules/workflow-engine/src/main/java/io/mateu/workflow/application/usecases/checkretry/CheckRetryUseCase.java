package io.mateu.workflow.application.usecases.checkretry;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessCommand;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepType;
import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * Wakes the steps of one process whose retry backoff has elapsed. The timeout scheduler found the
 * process (a due AWAITING_RETRY step) and fans out to here; this releases each due retry back to
 * CREATED and steps the process over once, which re-dispatches them.
 *
 * <p>Idempotent and safe to redeliver: a step already released (CREATED) is no longer AWAITING_RETRY
 * so it is not found again, and step-over only dispatches steps whose preconditions still hold.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CheckRetryUseCase {

    final StepExecutionRepository stepExecutionRepository;
    final ProcessRepository processRepository;
    final StepOverProcessUseCase stepOverProcessUseCase;

    public void handle(CheckRetryCommand command) {
        var now = EngineClock.now();
        var due = stepExecutionRepository.findDueRetriesByProcessId(command.processId(), now);
        if (due.isEmpty()) {
            return;
        }
        // A paused process freezes its retry clocks, exactly like its timers and timeouts: nothing
        // is re-dispatched until it resumes. The resume moves the backoff wake forward by the pause
        // (StepExecution.withStartedAt), so the retry fires once the rest of its backoff elapses.
        if (isPaused(command.processId())) {
            return;
        }
        due.forEach(stepExecution -> {
            stepExecution.releaseForRetry();
            if (startedByTheEngine(stepExecution)) {
                // A compensation or a group's fallback has no way in of its own: the rollback started
                // it, and while the process is failed the step-over below starts nothing. Leaving it
                // to the step-over left it CREATED forever, its saga never finished. Start it again
                // here, the way the rollback started it the first time.
                processRepository.findById(command.processId()).ifPresent(stepExecution::start);
            }
            stepExecutionRepository.save(stepExecution);
        });
        stepOverProcessUseCase.handle(new StepOverProcessCommand(command.processId()));
    }

    /**
     * Whether only the engine starts this step: no link leads to it and it is not an entry point
     * (a compensation, a group's fallback). A forEach iteration is driven by its container, as ever.
     */
    static boolean startedByTheEngine(StepExecution stepExecution) {
        if (stepExecution.isIteration()) {
            return false;
        }
        Step step;
        try {
            step = pojoFromJson(stepExecution.getStepJson(), Step.class);
        } catch (RuntimeException e) {
            return false;
        }
        return step != null && step.resolvedPreconditions().isEmpty()
                && !StepType.START.equals(step.type()) && !StepType.WAIT_FOR_MESSAGE.equals(step.type());
    }

    private boolean isPaused(String processId) {
        return processRepository.findById(processId)
                .map(process -> ProcessStatus.PAUSED.equals(process.getStatus()))
                .orElse(false);
    }
}
