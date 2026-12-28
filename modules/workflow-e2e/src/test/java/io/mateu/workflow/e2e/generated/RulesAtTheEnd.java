package io.mateu.workflow.e2e.generated;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * What must be true once everything is over: judged by what the worker saw, which is all a real system would have.
 */
abstract class RulesAtTheEnd extends RulesAtEveryMoment {

    RulesAtTheEnd(EngineAtWork node, GeneratedCase c) {
        super(node, c);
    }

    // ── what must be true once everything is over ──

    void judge() {
        for (var p : processes) {
            var now = new HashMap<String, StepExecution>();
            p.steps.stream().filter(e -> !e.isSuperseded() && !e.isIteration()).forEach(e -> now.put(e.getStepId(), e));
            for (var e : p.steps) {
                if (p.status != ProcessStatus.ERROR && !e.isSuperseded() && !e.getStatus().isTerminal()) {
                    problem("left-open", p.name + " is " + p.status + " and " + e.getStepId() + " is " + e.getStatus());
                }
            }
            judgeTheUndoing(p, now);
            if (p.status == ProcessStatus.COMPLETED) {
                judgeTheWork(p, now);
            }
            if (p.parent != null) {
                var above = p.parent.steps.stream().filter(e -> e.getId().equals(p.parentExecution)).findFirst().orElse(null);
                if (above != null && !goesOnWithout(p, above) && !above.isSuperseded() && lastChildOf(p.parent, above) == p && above.getStatus() == StepExecutionStatus.ERROR
                        && p.status == ProcessStatus.COMPLETED && (p.parent.status != ProcessStatus.COMPENSATED
                        || p.parent.flow.steps.get(p.parentStep).undoneBy() != null)) {
                    problem("child-disagrees", p.name + " is COMPLETED and its parent's step is ERROR, " + p.parent.status);
                }
            }
        }
        for (var lock : List.of("ops", "hotel", "room", "whole", "kid")) {
            if (!free(lock)) {
                problem("lock-left", lock + " is still held, and everything is over");
            }
        }
        if (node.parkedEvents() > 0) {
            problem("parked", node.parkedEvents() + " events were set aside as defective");
        }
    }

    void judgeTheWork(AProcess p, Map<String, StepExecution> now) {
        if (now.values().stream().noneMatch(e -> e.getStatus() == StepExecutionStatus.COMPLETED
                && "END".equals(p.flow.steps.get(e.getStepId()).type()))) {
            problem("not-all-done", p.name + " is COMPLETED and reached no END " + state(p));
        }
        for (var info : p.flow.steps.values()) {
            var e = now.get(info.id());
            if (e == null || e.getStatus() != StepExecutionStatus.COMPLETED || info.after().isEmpty()) {
                continue;
            }
            java.util.function.Predicate<String> done = step -> now.get(step) != null && now.get(step).getStatus() == StepExecutionStatus.COMPLETED;
            if (!(info.any() ? info.after().stream().anyMatch(done) : info.after().stream().allMatch(done))) {
                problem("not-all-done", p.name + "." + info.id() + " is COMPLETED and what it waits for is not " + state(p));
            }
            if (info.node() == null || p.byHand.contains(info.id()) || !(info.type().equals("ACTION") || info.type().equals("PROCESS"))) {
                continue;
            }
            var each = info.node().kind == GeneratedFlow.Kind.EACH || info.node().kind == GeneratedFlow.Kind.EACH_CHILD;
            for (int i = 0; i < (each && !info.id().startsWith("alt") ? info.node().items : 1); i++) {
                var item = each ? String.valueOf((char) ('A' + i)) : null;
                var times = works.stream().filter(work -> work.live && work.process == p && work.step.equals(info.id())
                        && java.util.Objects.equals(work.item, item)).count();
                if (times > 1 || times == 0 && !(each && info.node().onFailure.equals("continue"))) {
                    problem("not-all-done", p.name + "." + info.id() + (each ? "[" + item + "]" : "") + " was done " + times + " times "
                            + state(p));
                }
            }
        }
    }

    void judgeTheUndoing(AProcess p, Map<String, StepExecution> now) {
        var failedGroups = new HashSet<String>();
        p.flow.routes.forEach((group, route) -> {
            if (now.get(route) != null && now.get(route).getStatus() == StepExecutionStatus.COMPLETED) {
                failedGroups.add(group);
            }
        });
        var asked = new ArrayList<>(p.undone);
        for (var work : works.stream().sorted(Comparator.comparing((Work work) -> !work.live).thenComparing(work -> work.token == null)).toList()) {
            if (work.process != p) {
                continue;
            }
            var info = p.flow.steps.get(work.step);
            if (info.undoneBy() == null) {
                continue;
            }
            var undo = asked.stream().filter(u -> u.step().equals(info.undoneBy()) && (work.token == null || work.token.equals(u.token()))).findFirst().orElse(null);
            asked.remove(undo);
            boolean must = work.live && (p.status == ProcessStatus.COMPENSATED
                    || p.status == ProcessStatus.COMPLETED && info.group() != null && failedGroups.contains(info.group()));
            boolean may = must || !work.live || p.status != ProcessStatus.COMPLETED || !work.time.isBefore(endOf(p));
            if (must && undo == null && p.status == ProcessStatus.COMPLETED && now.get(info.undoneBy()) != null
                    && now.get(info.undoneBy()).getStatus() == StepExecutionStatus.ERROR
                    && now.get(info.undoneBy()).getFinishedAt() != null && !now.get(info.undoneBy()).getFinishedAt().isBefore(endOf(p))) {
                continue; // its undoing was tried, and failed for good once the process was over: the step says so
            }
            if (must && undo == null) {
                problem("not-undone", work.name() + " stands and " + p.name + " is " + p.status + "; undone " + p.undone + " " + state(p));
            }
            if (!may && undo != null) {
                problem("undone-for-nothing", work.name() + " was undone and " + p.name + " is " + p.status + " " + state(p));
            }
        }
        if (!asked.isEmpty()) {
            problem("undone-what-was-not-done", p.name + ": " + asked + " of " + works.stream().filter(w -> w.process == p).map(Work::name).toList());
        }
        p.undone.sort(Comparator.comparingInt(Undo::at)); // an answer given at once is noted after those it brought
        for (int i = 1; i < p.undone.size(); i++) {
            var first = p.undone.get(i - 1);
            var second = p.undone.get(i);
            var one = workOf(p, first);
            var two = workOf(p, second);
            if (first.token() != null && second.token() != null && one != null && two != null && onlyOneIs(first) && onlyOneIs(second) && one.time.isBefore(two.time) && !two.time.isAfter(undoingBegan(p))) {
                problem("wrong-order", p.name + ": " + one.name() + " (" + one.time + ") was undone before " + two.name() + " (" + two.time + ")");
            }
        }
    }

    /** The children of one process that make up no reference of their own have the one it had. */
    private boolean onlyOneIs(Undo undo) {
        return works.stream().filter(work -> undo.token().equals(work.token)).count() == 1;
    }

    /** When its undoing began: what was done after that is undone in a later round, as the docs say. */
    LocalDateTime undoingBegan(AProcess p) {
        return tasks.stream().filter(t -> t.process == p && t.undoes()).map(t -> t.time).min(Comparator.naturalOrder()).orElse(LocalDateTime.MIN);
    }

    LocalDateTime endOf(AProcess p) {
        return p.steps.stream().filter(e -> "END".equals(p.flow.steps.get(e.getStepId()).type()) && e.getStatus() == StepExecutionStatus.COMPLETED)
                .map(StepExecution::getFinishedAt).findFirst().orElse(LocalDateTime.MIN);
    }

    Work workOf(AProcess p, Undo undo) {
        return works.stream().filter(work -> work.process == p && java.util.Objects.equals(work.token, undo.token())
                && undo.step().equals(p.flow.steps.get(work.step).undoneBy())).findFirst().orElse(null);
    }
}
