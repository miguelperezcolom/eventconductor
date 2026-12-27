package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.StepOverTooLargeException;
import io.mateu.workflow.application.out.TooLargeToStoreException;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.services.StepExecutions;
import io.mateu.workflow.domain.services.StepGroups;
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

    /** Fails what a pass of a process's step-over could not store. Outside its transaction, which is lost. */
    public boolean failedAfter(StepOverTooLargeException refused) {
        return failedInAPass(refused.processId(), refused.started(), new TooLargeToStoreException(refused.processId(),
                DatabaseRefusals.statementLimit(refused), refused));
    }

    /**
     * Fails the step a pass was about when what did not fit was the process: the forEach whose iterations have all
     * ended, for the pass was collecting what they returned, or else the steps it was starting, which are stored as
     * not started yet.
     *
     * @param started the step executions that had started by the end of the pass, stored or not
     */
    public boolean failedInAPass(String processId, List<String> started, TooLargeToStoreException reason) {
        var stored = stepExecutions.findByProcessId(processId);
        var refused = stored.stream().filter(step -> step.getStatus() == StepExecutionStatus.PENDING && step.isContainer())
                .filter(container -> {
                    var iterations = StepExecutions.iterationsOf(container, stored);
                    return !iterations.isEmpty() && iterations.stream().allMatch(iteration -> iteration.getStatus().isTerminal());
                }).toList();
        if (refused.isEmpty()) {
            refused = stored.stream().filter(step -> started.contains(step.getId())
                    && (step.getStatus() == StepExecutionStatus.CREATED
                    || step.getStatus() == StepExecutionStatus.AWAITING_RETRY)).toList();
        }
        // A step that only starts writes nothing of its own: beside a TRANSFORM, it is not the one that did not fit.
        var transforms = refused.stream().filter(step -> {
            var definition = StepGroups.step(step);
            return definition != null && definition.type() == StepType.TRANSFORM;
        }).toList();
        boolean failed = false;
        for (var step : transforms.isEmpty() ? refused : transforms) {
            failed |= failed(step.getId(), reason);
        }
        return failed;
    }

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
