package io.mateu.workflow.e2e.generated;

import io.mateu.workflow.application.out.LockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.e2e.support.Definitions;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * What must be true after every action: nothing done is forgotten or done twice, a step and its child agree, and
 * one process at a time works, or undoes its work, inside a lock.
 */
abstract class RulesAtEveryMoment extends PlayedCase {

    RulesAtEveryMoment(EngineAtWork node, GeneratedCase c) {
        super(node, c);
    }

    // ── after every action ──

    void look() {
        settle();
        var repository = node.get(ProcessRepository.class);
        var executions = node.get(StepExecutionRepository.class);
        for (int i = 0; i < processes.size(); i++) {
            var p = processes.get(i);
            if (p.id == null) {
                var process = repository.findByBusinessKey(p.key).orElse(null);
                if (process == null) {
                    continue;
                }
                p.id = process.getId();
            }
            var process = repository.findById(p.id).orElseThrow();
            p.status = process.getStatus();
            if (p.status != ProcessStatus.RUNNING && p.status != ProcessStatus.PAUSED && p.status != ProcessStatus.PENDING) {
                p.stopped = trace.size();
            }
            p.steps = executions.findByProcessId(p.id);
            // the children no worker has heard of yet
            for (var e : p.steps) {
                if (e.getStepId().startsWith("child") || e.getStepId().startsWith("kids")) {
                    for (var child : io.mateu.workflow.application.usecases.process.parentnotify.ChildProcesses.of(repository, e.getId())) {
                        processOf(child.getId());
                    }
                }
            }
        }
        for (var p : processes) {
            if (p.parent != null && p.status == ProcessStatus.COMPENSATED && p.flow.undoEnd) {
                for (var above = p.parent; above != null; above = above.parent) {
                    above.childUndoesItself = true;
                }
            }
            if (p.id != null) {
                lookAtTheWorkOf(p);
                lookAtTheParentOf(p);
                p.reopening = Set.of();
            }
        }
        lookAtTheLocks();
    }

    void lookAtTheWorkOf(AProcess p) {
        var byId = new HashMap<String, StepExecution>();
        p.steps.forEach(e -> byId.put(e.getId(), e));
        for (var work : works) {
            if (work.process != p || !work.live) {
                continue;
            }
            var e = byId.get(work.execution);
            if (e == null || e.getStatus() != StepExecutionStatus.COMPLETED || e.isSuperseded()) {
                work.live = false;
                if (!p.reopening.contains(work.step)) {
                    problem("forgotten", work.name() + " was done and is now " + (e == null ? "gone" : e.getStatus()));
                }
            }
        }
        for (var e : p.steps) {
            var info = p.flow.steps.get(e.getStepId());
            if (info == null || !info.type().equals("PROCESS") || e.isContainer() || e.isSuperseded()
                    || e.getStatus() != StepExecutionStatus.COMPLETED) {
                continue;
            }
            var child = lastChildOf(p, e);
            var had = works.stream().filter(work -> work.live && work.execution.equals(e.getId())).findFirst().orElse(null);
            if (had != null && (had.child == null || had.child == child || child == null || child.status != ProcessStatus.COMPLETED)) {
                continue;
            }
            if (had != null) {
                had.live = false; // opened again and done again by a new child, all in one go
                if (!p.reopening.contains(had.step)) {
                    problem("repeated", had.name() + " was done again by " + child.name);
                }
            }
            if (child == null || child.status != ProcessStatus.COMPLETED) {
                problem("child-disagrees", p.name + "." + e.getStepId() + " is COMPLETED and its child is " + (child == null ? "not there"
                        : child.status));
                continue;
            }
            var ref = Definitions.variable(node.get(ProcessRepository.class).findById(child.id).orElseThrow(), "ref");
            did(p, e.getStepId(), e, itemOf(e), ref);
            works.getLast().child = child;
        }
    }

    void lookAtTheLocks() {
        var inside = new LinkedHashMap<String, Map<AProcess, String>>();
        for (var task : tasks) {
            if (!atWork(task)) {
                continue;
            }
            var step = task.step();
            int since = task.at;
            for (var p = task.process; p != null; since = p.born, step = p.parentStep, p = waitingParentOf(p)) {
                // a child from before its parent stopped, and let its locks go, is not in the sections it goes back to
                boolean works = (p.status == ProcessStatus.RUNNING || p.status == ProcessStatus.PAUSED) && since >= p.stopped;
                boolean undoes = p == task.process && task.undoes() && p.status == ProcessStatus.ERROR;
                if (!works && !undoes) {
                    break;
                }
                if (p.flow.processLock != null) {
                    inside.computeIfAbsent(p.flow.processLock, k -> new LinkedHashMap<>()).put(p, task.toString());
                }
                if (works && p.flow.steps.get(step) != null) {
                    for (var lock : p.flow.steps.get(step).inside()) {
                        inside.computeIfAbsent(lock, k -> new LinkedHashMap<>()).put(p, task.toString());
                    }
                }
                if (undoes) {
                    for (var lock : sectionsItStoppedIn(p, undoneBy(task))) {
                        inside.computeIfAbsent(lock, k -> new LinkedHashMap<>()).put(p, task.toString());
                    }
                }
            }
        }
        inside.forEach((lock, who) -> {
            if (who.size() > 1) {
                problem("two-inside", lock + ": " + who.values());
            } else if (free(lock)) {
                problem("without-lock", who.values() + " works inside " + lock + ", which nobody holds");
            }
        });
    }

    /** What the worker is undoing: with a compensation that several steps share, the one whose work it was given. */
    private Set<String> undoneBy(Task task) {
        var of = works.stream().filter(work -> work.process == task.process && task.ref != null && task.ref.equals(work.token)).map(work -> work.step)
                .collect(java.util.stream.Collectors.toSet());
        return of.isEmpty() ? task.process.flow.undoes.get(task.step()) : of;
    }

    /** The locks of the sections that any of {@code steps} is in and that the process had not left when it stopped. */
    private static Set<String> sectionsItStoppedIn(AProcess p, Set<String> steps) {
        var locks = new java.util.HashSet<String>();
        steps.forEach(step -> locks.addAll(p.flow.steps.get(step).inside()));
        locks.removeIf(lock -> p.steps.stream().anyMatch(e -> !e.isSuperseded() && (e.getStatus() == StepExecutionStatus.COMPLETED
                ? lock.equals(p.flow.unlockSteps.get(e.getStepId())) : lock.equals(p.flow.lockSteps.get(e.getStepId())))));
        return locks;
    }

    /**
     * A child that is at work has a parent that waits for it, or that went on without it. One whose step
     * was cancelled may finish when the parent is not running: a parent that is undone because a step completed after
     * its time was up lets the children it has go on.
     */
    private void lookAtTheParentOf(AProcess p) {
        if (p.parent == null || p.status != ProcessStatus.RUNNING) {
            return;
        }
        var above = p.parent.steps.stream().filter(e -> e.getId().equals(p.parentExecution)).findFirst().orElse(null);
        if (above != null && !goesOnWithout(p, above) && above.getStatus().isTerminal()
                && (above.getStatus() != StepExecutionStatus.CANCELLED || p.parent.status == ProcessStatus.RUNNING)) {
            problem("for-nobody", p.name + " is at work, and the step of " + p.parent.name + " that started it is " + above.getStatus());
        }
    }

    /** It is one item of a forEach that goes on with the rest, or its parent completed without it. */
    static boolean goesOnWithout(AProcess p, StepExecution above) {
        return p.parent.status == ProcessStatus.COMPLETED || above.isIteration()
                && "continue".equals(p.parent.flow.steps.get(p.parentStep).node().onFailure);
    }

    /** The parent whose step still waits for {@code p}: completed by hand, it has gone on without it. */
    private static AProcess waitingParentOf(AProcess p) {
        return p.parent == null || p.parent.steps.stream().anyMatch(e -> e.getId().equals(p.parentExecution)
                && e.getStatus().isTerminal()) ? null : p.parent;
    }

    boolean free(String lock) {
        var locks = node.get(LockService.class);
        if (locks.tryAcquire(lock, "B-" + run, "probe") != LockService.Outcome.ACQUIRED) {
            return false;
        }
        locks.release(lock, "B-" + run, "probe");
        return true;
    }
}
