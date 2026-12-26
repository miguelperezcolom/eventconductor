package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.TooLargeToStoreException;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Fails the step whose data the store refuses for its size. Nothing else would: the refused write is the one that
 * would have said that the step ran, and made again it is refused again, so the process stayed RUNNING with nobody
 * at it and no word of why.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StepTooLargeService {

    final StepExecutionRepository stepExecutions;
    final ProcessRepository processes;
    final ProcessLockService processLockService;

    /**
     * Fails for good the step execution, as it is stored, with the reason in its log and without the variables, which
     * are what does not fit. False when it is not there or has already ended: then the refusal is still the caller's.
     */
    public boolean failed(String stepExecutionId, TooLargeToStoreException reason) {
        stepExecutions.forget(List.of(stepExecutionId));
        var processId = stepExecutions.findById(stepExecutionId).map(StepExecution::getProcessId).orElse(null);
        if (processId == null) {
            return false;
        }
        var failed = new boolean[1];
        ProcessLockService.runExclusivelyOrThrow(processLockService, processId, () -> {
            var step = stepExecutions.findById(stepExecutionId).orElse(null);
            if (step == null || step.getStatus().isTerminal() || processes.findById(processId).isEmpty()) {
                return;
            }
            log.error("Step {} of process {} fails: {}", step.getStepId(), processId, reason.getMessage());
            step = step.withVariables(List.of());
            step.logError(reason.getMessage());
            step.updateStatus(StepExecutionStatus.ERROR, true);
            failed[0] = true;
            stepExecutions.save(step);
        });
        return failed[0];
    }
}
