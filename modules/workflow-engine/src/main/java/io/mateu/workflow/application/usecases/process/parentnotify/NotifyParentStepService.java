package io.mateu.workflow.application.usecases.process.parentnotify;

import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.List;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

/**
 * Completes (or errors) the parent PROCESS step execution when a child process reaches a
 * terminal status. Must be called from every seam where a process is saved with a terminal
 * status (step-over, step-execution-driven updates, cancellation).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class NotifyParentStepService {

    final StepExecutionRepository stepExecutionRepository;
    // ObjectProvider (not direct injection): UpdateStepExecutionUseCase sits on the same
    // step-update pipeline as the use cases that call this service, so a direct constructor
    // dependency could close an injection cycle.
    final ObjectProvider<UpdateStepExecutionUseCase> updateStepExecutionUseCase;

    public void processReachedTerminalStatus(Process process) {
        if (process.getParentStepExecutionId() == null) {
            return;
        }
        if (process.getContinuedAsProcessId() != null) {
            // A CONTINUE_AS_NEW handed the work on to the next run of the chain, which carries the same
            // parent step: the parent hears when the LAST run ends, not when this one does.
            return;
        }
        var parentStepExecution = stepExecutionRepository.findById(process.getParentStepExecutionId()).orElse(null);
        if (parentStepExecution == null) {
            log.warn("Child process {} references unknown parent step execution {}",
                    process.getId(), process.getParentStepExecutionId());
            return;
        }
        boolean completedForACancelledRun = ProcessStatus.COMPLETED.equals(process.getStatus())
                && StepExecutionStatus.CANCELLED.equals(parentStepExecution.getStatus())
                && !parentStepExecution.isContainer();
        if (!StepExecutionStatus.PENDING.equals(parentStepExecution.getStatus()) && !completedForACancelledRun) {
            // Idempotency: the parent step already left its wait (earlier notification,
            // timeout, cancellation, …) — a late or redelivered notification must not
            // resurrect it.
            //
            // Except a child that COMPLETED for a parent step the parent cancelled meanwhile — a
            // forEach iteration whose forEach failed fast, or a PROCESS step on a parallel branch the
            // rollback cancelled — while this child was finishing: its work happened, so it is
            // reported. The step update decides (UpdateStepExecutionUseCase#isLateCompletionOfACancelledRun):
            // it keeps the run as a completed one for the saga to compensate when its step declares a
            // compensation and the parent is rolling back, and drops it otherwise, as before.
            return;
        }
        var step = pojoFromJson(parentStepExecution.getStepJson(), Step.class);
        if (ProcessStatus.COMPLETED.equals(process.getStatus())) {
            var outputVariables = step.outputVariables() == null ? List.<String>of() : step.outputVariables();
            // With an output mapping the step's expressions read the child's variables — all of them — and
            // only what they compute is written (UpdateStepExecutionUseCase#mappedOutput).
            var variables = process.getVariables() == null ? List.<Variable>of()
                    : step.output() != null ? process.getVariables()
                    : process.getVariables().stream()
                            .filter(variable -> outputVariables.contains(variable.name()))
                            .toList();
            updateStepExecutionUseCase.getObject().handle(new UpdateStepExecutionCommand(
                    process.getParentStepExecutionId(),
                    variables,
                    "Child process " + process.getId() + " completed",
                    StepExecutionStatus.COMPLETED));
        } else if (ProcessStatus.ERROR.equals(process.getStatus())
                || ProcessStatus.CANCELLED.equals(process.getStatus())
                // A child that rolled back (COMPENSATED) or could not finish rolling back
                // (COMPENSATION_FAILED) still failed from the parent's point of view: fail the
                // parent PROCESS step. In practice the child already errored (and notified) before
                // compensating, so this is usually a no-op guarded by the parent's terminal-status
                // idempotency above.
                || ProcessStatus.COMPENSATED.equals(process.getStatus())
                || ProcessStatus.COMPENSATION_FAILED.equals(process.getStatus())) {
            // The failure carries the child's business error code up, so an error boundary on the scope
            // (or on a scope around it) can catch it: CODE: Child process … ended ERROR.
            var code = failureCodeOf(process);
            updateStepExecutionUseCase.getObject().handle(new UpdateStepExecutionCommand(
                    process.getParentStepExecutionId(),
                    List.of(),
                    (code == null ? "" : code + ": ") + "Child process " + process.getId() + " ended " + process.getStatus(),
                    StepExecutionStatus.ERROR));
        }
    }

    /**
     * The business error code a child's failure carries up to its PROCESS step: {@code CANCELLED} for a
     * cancelled child, {@code COMPENSATED} for one that rolled itself back without a failing step (an END
     * with {@code compensate}), otherwise the code of the step whose failure failed it — the latest one to
     * fail, a timeout reading {@code TIMEOUT}. Null when that step failed without a code.
     */
    private String failureCodeOf(Process process) {
        if (ProcessStatus.CANCELLED.equals(process.getStatus())) {
            return io.mateu.workflow.domain.services.ScopeBoundaries.CANCELLED_CODE;
        }
        var failed = io.mateu.workflow.domain.services.StepExecutions.current(
                        stepExecutionRepository.findByProcessId(process.getId())).stream()
                .filter(execution -> execution.getStatus() == StepExecutionStatus.ERROR
                        || execution.getStatus() == StepExecutionStatus.TIMEOUT)
                .filter(execution -> !execution.isCleanupCompensation())
                .filter(execution -> !io.mateu.workflow.domain.services.ScopeBoundaries.isHandledFailure(execution))
                .max(java.util.Comparator.comparing(StepExecution::getFinishedAt,
                        java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())))
                .orElse(null);
        if (failed == null) {
            return ProcessStatus.COMPENSATED.equals(process.getStatus())
                    ? io.mateu.workflow.domain.services.ScopeBoundaries.COMPENSATED_CODE : null;
        }
        return io.mateu.workflow.domain.services.ScopeBoundaries.failureCodeOf(failed);
    }
}
