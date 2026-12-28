package io.mateu.workflow.application.usecases.process.parentnotify;

import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.usecases.process.operate.OperatorAudit;
import io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase;
import io.mateu.workflow.domain.aggregates.ForEach;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.services.StepExecutions;
import io.mateu.workflow.domain.services.StepGroups;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An operator picks up a child process that failed or was cancelled: a retry, a restart, a step retried or completed
 * by hand, a retry from a step. Its parent's PROCESS step failed with it, and a step that has failed takes no answer:
 * the child's work would be done for nobody, and once more by the child the parent starts when it is retried.
 *
 * <p>So the parent goes on with its child: its step waits for it again and the parent runs again, exactly as if the
 * child had not ended yet. Where the parent cannot do that — it was rolled back or cancelled, it went on another way,
 * it has to take its locks again first — the child is not picked up, and the refusal says what to do instead. A parent
 * that finished without the child has nothing to go on with, and the child is picked up by itself.
 *
 * <p>The parents go on because of the operator, so the operator has to be allowed to operate each of them, as if they
 * had asked for it there ({@link ProcessOperationsService#authorizeCommand}); each one's log says who it was. A child
 * whose parent they may not operate is not picked up: alone, its work would be done again when the parent is retried.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PickUpChildService {

    final ProcessRepository processRepository;
    final StepExecutionRepository stepExecutionRepository;
    final ProcessLockService processLockService;
    final StepOverProcessUseCase stepOverProcessUseCase;
    final OperatorAudit audit;
    // A provider: the doors' service asks this one.
    final ObjectProvider<ProcessOperationsService> operations;

    /** All that is said of a parent the operator may not operate, whatever became of it. */
    static final String NOT_ALLOWED = "it can only go on together with the process that started it, and you may not operate"
            + " every process that would go on with it";

    /**
     * Why {@code child} is not picked up now; null when it may be, or is nobody's child, or has not stopped.
     *
     * @param caller the operator, as the door identified them; null for nobody, who may operate what asks for nothing
     */
    public String whyNot(Process child, AuthorizationContext caller) {
        if (child.getParentStepExecutionId() == null
                || child.getStatus() != ProcessStatus.ERROR && child.getStatus() != ProcessStatus.CANCELLED) {
            return null;
        }
        var later = ChildProcesses.whyNotRevive(processRepository, child);
        if (later != null) {
            return later;
        }
        var step = stepExecutionRepository.findById(child.getParentStepExecutionId()).orElse(null);
        var parent = step == null ? null : processRepository.findById(step.getProcessId()).orElse(null);
        if (parent == null || finishedWithout(step, parent)) {
            return null;
        }
        var steps = stepExecutionRepository.findByProcess(parent);
        var why = whyNot(child, step, parent, steps);
        if ((why != null || hasFailed(step)) && !mayOperate(parent, caller)) {
            return NOT_ALLOWED;
        }
        if (why != null || !hasFailed(step) || !goesOn(parent, step, steps)) {
            return why;
        }
        var above = whyNot(parent, caller);
        return above == null || above.equals(NOT_ALLOWED) ? above
                : "its parent process " + parent.getId() + " cannot go on: " + above;
    }

    /** All that the log of the child says of a parent that not everybody who reads that log may read. */
    static final String TOLD_TO_WHO_MAY = "it can only go on together with the process that started it, which did not take it"
            + " back; whoever may operate every process that would go on with it is told why when they ask";

    /**
     * Leaves in the log of a child that was not picked up who asked for it, and why it was not: whoever asked may
     * have been told that it was going to be.
     */
    public void recordRefusal(Process child, String stepExecutionId, String operation, AuthorizationContext caller, String why) {
        audit.refused(child.getId(), stepExecutionId, operation, caller == null ? null : caller.subject(), null,
                forTheLog(child, why));
    }

    /** {@code why}, when it is what anybody would be told: the child's log is read by who may read the child. */
    public String forTheLog(Process child, String why) {
        return !why.equals(NOT_ALLOWED) && why.equals(whyNot(child, null)) ? why : TOLD_TO_WHO_MAY;
    }

    private boolean mayOperate(Process parent, AuthorizationContext caller) {
        try {
            operations.getObject().authorizeCommand(parent.getId(), "go on with a child of", caller);
            return true;
        } catch (FlowAuthorizationDeniedException refused) {
            return false;
        }
    }

    /**
     * Whether the parent is done with this child, however it ended: it completed, or the child was for one item of a
     * forEach that goes on with the rest.
     */
    private boolean finishedWithout(StepExecution step, Process parent) {
        if (!hasFailed(step)) {
            return false;
        }
        if (parent.getStatus() == ProcessStatus.COMPLETED) {
            return true;
        }
        if (!step.isIteration() || parent.getStatus() == ProcessStatus.CANCELLED
                || parent.getStatus() == ProcessStatus.COMPENSATED || parent.getStatus() == ProcessStatus.COMPENSATION_FAILED) {
            return false;
        }
        var container = stepExecutionRepository.findById(step.getParentExecutionId()).orElse(null);
        var definition = container == null ? null : StepGroups.step(container);
        return definition != null && definition.forEach() != null
                && ForEach.CONTINUE.equals(definition.forEach().failurePolicy())
                && !hasFailed(container) && container.getStatus() != StepExecutionStatus.CANCELLED
                && !ProcessOperationRules.rollingBack(parent, stepExecutionRepository.findByProcess(parent));
    }

    /** What the parent itself has against waiting for {@code child} again. */
    private String whyNot(Process child, StepExecution step, Process parent, List<StepExecution> steps) {
        var its = "step " + step.getStepId() + " of its parent process " + parent.getId();
        switch (step.getStatus()) {
            case PENDING, RUNNING, AWAITING_RETRY -> {
                return isStartingAnother(step, child) ? its + " is starting another child process, which is the one it will"
                        + " wait for" : null;
            }
            case ERROR, TIMEOUT -> { }
            default -> {
                return its + " is " + step.getStatus() + " and does not wait for it any more" + (parent.getStatus()
                        == ProcessStatus.CANCELLED ? ": retry the parent, which starts a new child process" : "");
            }
        }
        if (step.isSuperseded()) {
            return its + " has run again since, and does not wait for it any more";
        }
        if (step.isIteration()) {
            return "it was started for one item of the forEach of " + its + ": retry the parent, which runs the items that"
                    + " failed again";
        }
        if (parent.getStatus() != ProcessStatus.ERROR && parent.getStatus() != ProcessStatus.RUNNING
                && parent.getStatus() != ProcessStatus.PAUSED) {
            return "its parent process " + parent.getId() + " is " + parent.getStatus() + " and does not wait for it any more"
                    + (parent.getStatus() == ProcessStatus.CANCELLED
                    ? ": retry the parent, which starts a new child process" : "");
        }
        var held = ProcessOperationRules.whyNotRetryStep(parent, step, steps);
        if (held == null) {
            held = ProcessOperationRules.agentUnderReview(steps);
        }
        if (held != null) {
            return its + " cannot wait for it again: " + held;
        }
        if (stepOverProcessUseCase.gaveUpItsLocks(parent, steps)) {
            return "its parent process " + parent.getId() + " gave up its lock when it failed: retry the parent, which takes"
                    + " it again and starts a new child process";
        }
        var other = otherFailure(step, steps);
        if (other != null && hasCompensation(step)) {
            return "step " + other.getStepId() + " of its parent process " + parent.getId() + " failed too, and while it does"
                    + " what this process did would be undone as soon as it is done: retry the parent, or that step"
                    + " first and then this process again: the step does not run until this process is picked up too";
        }
        return null;
    }

    /** Another step that failed keeps the parent failed: it goes on when that one is dealt with. */
    private static boolean goesOn(Process parent, StepExecution step, List<StepExecution> steps) {
        return parent.getStatus() == ProcessStatus.ERROR && otherFailure(step, steps) == null;
    }

    private static StepExecution otherFailure(StepExecution step, List<StepExecution> steps) {
        return StepExecutions.current(steps).stream()
                .filter(se -> !se.getId().equals(step.getId()) && ProcessOperationRules.holdsTheFlow(se))
                .findFirst().orElse(null);
    }

    private static boolean hasCompensation(StepExecution execution) {
        var step = StepGroups.step(execution);
        return step != null && step.compensable() && step.compensationStepId() != null && !step.compensationStepId().isBlank();
    }

    /** Its step was dispatched again after this child ended, so the next child is on its way. */
    private static boolean isStartingAnother(StepExecution step, Process child) {
        return step.getStatus() != StepExecutionStatus.AWAITING_RETRY && step.getStartedAt() != null
                && child.getFinished() != null && child.getFinished().isBefore(step.getStartedAt())
                && !step.waitsAgainFor(child.getId());
    }

    /**
     * Right before {@code child} is picked up: its parent waits for it again, and runs again; its parent's parent
     * first, all the way up. To be called holding the child's lock, which is the order in which a child that ends
     * tells its parent. The parents are stored first: cut short, the child is still there to be picked up again.
     *
     * @return why the child must be left as it is; null when it can go on
     */
    public String pickUp(Process child, AuthorizationContext caller) {
        var why = whyNot(child, caller);
        if (why != null || child.getParentStepExecutionId() == null) {
            return why;
        }
        var failed = stepExecutionRepository.findById(child.getParentStepExecutionId()).orElse(null);
        if (failed == null || !hasFailed(failed)) {
            return null;
        }
        var its = processRepository.findById(failed.getProcessId()).orElse(null);
        if (its == null || finishedWithout(failed, its)) {
            log.info("Process {} is picked up by itself: the process that started it went on without it", child.getId());
            return null;
        }
        var refused = new AtomicReference<String>();
        ProcessLockService.runExclusivelyOrThrow(processLockService, failed.getProcessId(),
                () -> refused.set(waitAgain(child, failed.getProcessId(), caller)));
        return refused.get();
    }

    private static boolean hasFailed(StepExecution step) {
        return step.getStatus() == StepExecutionStatus.ERROR || step.getStatus() == StepExecutionStatus.TIMEOUT;
    }

    private String waitAgain(Process child, String parentId, AuthorizationContext caller) {
        var why = whyNot(child, caller);
        if (why != null) {
            return why;
        }
        var parent = processRepository.findById(parentId).orElseThrow();
        var steps = stepExecutionRepository.findByProcess(parent);
        var step = steps.stream().filter(se -> se.getId().equals(child.getParentStepExecutionId())).findFirst().orElseThrow();
        if (!hasFailed(step)) {
            return null; // it waits already
        }
        if (finishedWithout(step, parent)) {
            return null;
        }
        var goesOn = goesOn(parent, step, steps);
        if (goesOn) {
            why = pickUp(parent, caller);
            if (why != null) {
                return why;
            }
        }
        var reopened = ProcessOperationRules.restartExpiredGroupClocks(
                goesOn ? parent.withStatus(ProcessStatus.RUNNING).withFinished(null) : parent, List.of(step));
        if (reopened != parent) {
            processRepository.save(reopened);
        }
        step.waitAgainFor(child.getId(), reopened);
        stepExecutionRepository.save(step);
        audit.performed(reopened, step.getId(), OperatorAudit.GO_ON_WITH_CHILD, caller == null ? null : caller.subject(), null,
                "step " + step.getStepId() + " waits again for its child process " + child.getId() + ", which was picked up"
                        + (goesOn ? "; the process is running again" : ""));
        return null;
    }
}
