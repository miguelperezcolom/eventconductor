package io.mateu.workflow.application.usecases.process.parentnotify;

import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Step;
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
 *
 * <p>Two things are not an answer the parent step takes:
 *
 * <ul>
 *   <li>A child that failed and is <b>rolling back</b> (ERROR, its compensations running) has not ended:
 *       the parent hears when its rollback does — COMPENSATED or COMPENSATION_FAILED. Told at ERROR, a
 *       step with retries would start the next child while this one was still undoing its work.</li>
 *   <li>A child the step has <b>since replaced</b> — it ran its child again, as {@code parent:<id>#2} —
 *       is history to its parent. Retried or restarted by an operator, it runs on its own; only the
 *       step's latest child answers for the step.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class NotifyParentStepService {

    final StepExecutionRepository stepExecutionRepository;
    final io.mateu.workflow.application.out.ProcessRepository processRepository;
    // ObjectProvider (not direct injection): UpdateStepExecutionUseCase sits on the same
    // step-update pipeline as the use cases that call this service, so a direct constructor
    // dependency could close an injection cycle.
    final ObjectProvider<UpdateStepExecutionUseCase> updateStepExecutionUseCase;

    /**
     * Tells the parent again of a child that had already ended when one of its events was handled. The child is
     * stored as ended first and its parent told next, in two writes unless the store has a transaction around
     * them: when the database goes away in between, the event comes round again, but the child's status does not
     * change this time and nobody would tell the parent, which waited for good.
     *
     * <p>A no-op once the parent has heard. A child that ended before the parent step's current run started is
     * no answer to that run: the step is starting its child again, and until that child exists this one still
     * looks like the latest.
     */
    public void processHadReachedTerminalStatus(Process process) {
        if (process.getParentStepExecutionId() == null || process.getFinished() == null) {
            return;
        }
        var parentStepExecution = stepExecutionRepository.findById(process.getParentStepExecutionId()).orElse(null);
        if (parentStepExecution == null || !StepExecutionStatus.PENDING.equals(parentStepExecution.getStatus())
                || parentStepExecution.getStartedAt() == null
                || process.getFinished().isBefore(parentStepExecution.getStartedAt())) {
            return;
        }
        processReachedTerminalStatus(process);
    }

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
        // A step that timed out with retries left is waiting out its backoff with the child still
        // running: the retry re-attaches to that child, so the child completing meanwhile is the
        // outcome the step was waiting for. Dropped, the retry would find no live child and start a
        // second one — and the first one's work would be done and lost.
        boolean completedDuringTheBackoff = ProcessStatus.COMPLETED.equals(process.getStatus())
                && StepExecutionStatus.AWAITING_RETRY.equals(parentStepExecution.getStatus());
        if (!StepExecutionStatus.PENDING.equals(parentStepExecution.getStatus()) && !completedForACancelledRun
                && !completedDuringTheBackoff) {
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
        if (ProcessStatus.ERROR.equals(process.getStatus())
                && io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules.rollingBack(process,
                        stepExecutionRepository.findByProcess(process))) {
            // Not ended yet: the end of its rollback is what the parent is told (see the class comment).
            return;
        }
        var replacedBy = ChildProcesses.laterChildOf(processRepository, process);
        if (replacedBy != null) {
            log.warn("Child process {} ended {} but its parent step {} has since started child {}: only the"
                            + " latest child answers for the step — ignoring",
                    process.getId(), process.getStatus(), process.getParentStepExecutionId(), replacedBy.getId());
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
                // parent PROCESS step. This is where the parent hears of a child whose saga rolled
                // back — it was not told while the child was ERROR and compensating.
                || ProcessStatus.COMPENSATED.equals(process.getStatus())
                || ProcessStatus.COMPENSATION_FAILED.equals(process.getStatus())) {
            updateStepExecutionUseCase.getObject().handle(new UpdateStepExecutionCommand(
                    process.getParentStepExecutionId(),
                    List.of(),
                    "Child process " + process.getId() + " ended " + process.getStatus(),
                    StepExecutionStatus.ERROR));
        }
    }
}
