package io.mateu.workflow.application.usecases.process.parentnotify;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The child processes a PROCESS step execution has started, found by their deterministic business
 * keys.
 *
 * <p>The first child of step execution {@code X} is {@code parent:X}, and that is the only one most
 * steps ever have. A step that runs its child again — an automatic retry after the child failed, an
 * operator retry, a process restart — starts the next one as {@code parent:X#2}, then
 * {@code parent:X#3}, … The keys stay deterministic, so a redelivered creation event still finds the
 * child it already created, and the earlier children keep their keys and their history.
 */
public final class ChildProcesses {

    /** A child in one of these will not move again on its own: the parent is no longer waiting on it. */
    private static final Set<ProcessStatus> FINISHED = EnumSet.of(
            ProcessStatus.COMPLETED, ProcessStatus.ERROR, ProcessStatus.CANCELLED,
            ProcessStatus.COMPENSATED, ProcessStatus.COMPENSATION_FAILED);

    /** The business key of the first child of a PROCESS step execution. */
    public static String firstKey(String parentStepExecutionId) {
        return io.mateu.workflow.input.ReservedBusinessKeys.CHILD_PREFIX + parentStepExecutionId;
    }

    /** The business key of the {@code n}th child (1-based) of a PROCESS step execution. */
    public static String key(String parentStepExecutionId, int n) {
        return n <= 1 ? firstKey(parentStepExecutionId) : firstKey(parentStepExecutionId) + "#" + n;
    }

    /** Every child started so far, oldest first. One lookup per child, plus one. */
    public static List<Process> of(ProcessRepository processRepository, String parentStepExecutionId) {
        var children = new ArrayList<Process>();
        for (int n = 1; ; n++) {
            var child = processRepository.findByBusinessKey(key(parentStepExecutionId, n));
            if (child.isEmpty()) {
                return children;
            }
            children.add(child.get());
        }
    }

    public static boolean isFinished(Process child) {
        return child.getStatus() != null && FINISHED.contains(child.getStatus());
    }

    /**
     * Whether the child has ended for a step that would run its child again: {@link #isFinished}, and not
     * a failed child whose saga is still rolling back — ERROR is where that one passes through, and the
     * next child must not start while it is undoing its work.
     */
    public static boolean hasEnded(Process child, StepExecutionRepository stepExecutionRepository) {
        return isFinished(child) && !ProcessOperationRules.rollingBack(child, stepExecutionRepository.findByProcess(child));
    }

    /**
     * The child the parent step started after {@code child} — the step ran its child again, so this one is
     * history to it — or null when {@code child} is the step's latest (or is no PROCESS step's child).
     */
    public static Process laterChildOf(ProcessRepository processRepository, Process child) {
        if (child.getParentStepExecutionId() == null) {
            return null;
        }
        var children = of(processRepository, child.getParentStepExecutionId());
        int at = -1;
        for (int i = 0; i < children.size(); i++) {
            if (children.get(i).getId().equals(child.getId())) {
                at = i;
            }
        }
        // A run of a CONTINUE_AS_NEW chain that handed its key on is not under a key any more: the run
        // that holds the key answers, and that hand-over is handled where it happens.
        return at < 0 || at == children.size() - 1 ? null : children.get(children.size() - 1);
    }

    /**
     * Why a stopped child is not revived by a retry or a restart: its parent step has since started
     * another child, which is the one the step waits on — this one would run for nobody, beside it. Null
     * for the step's latest child, and for a process that is no PROCESS step's child.
     */
    public static String whyNotRevive(ProcessRepository processRepository, Process child) {
        var later = laterChildOf(processRepository, child);
        return later == null ? null : "its parent step has since started another child process (" + later.getId()
                + "), which is the one it waits on";
    }

    private ChildProcesses() {
    }
}
