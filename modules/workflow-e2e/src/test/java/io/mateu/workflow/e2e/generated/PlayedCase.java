package io.mateu.workflow.e2e.generated;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.security.AuthorizationContext;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What is known of a case while it is played: its processes, the tasks its worker was given, what it did, what it was asked
 * to undo, and the story of it all.
 */
abstract class PlayedCase {

    static final AuthorizationContext BOB = new AuthorizationContext("bob", List.of(), List.of());
    private static final Set<ProcessStatus> OVER = EnumSet.of(ProcessStatus.COMPLETED, ProcessStatus.CANCELLED,
            ProcessStatus.COMPENSATED, ProcessStatus.COMPENSATION_FAILED);
    private static int runs;
    /** What is wrong: a kind, by which failures are told apart, and the particulars. */
    record Problem(String kind, String what) {
        @Override
        public String toString() {
            return kind + ": " + what;
        }
    }

    static final class AProcess {
        String id;
        String key;
        String name;
        GeneratedFlow flow;
        AProcess parent;
        String parentStep;
        /** Its child ends in the END that rolls it back, as the flow says: no retry of this one ends well. */
        boolean childUndoesItself;
        String parentExecution;
        ProcessStatus status = ProcessStatus.PENDING;
        /** When it was last seen stopped: what was at a worker by then had its lock taken away under it. */
        int stopped = -1;
        /** The steps an operation in progress may run again. */
        Set<String> reopening = Set.of();
        boolean cancelledByHand;
        /** When it was first seen. */
        int born;
        List<StepExecution> steps = List.of();
        final List<Undo> undone = new ArrayList<>();
        final Set<String> byHand = new HashSet<>();
        int retries;
    }

    static final class Task {
        TaskExecutionRequested request;
        AProcess process;
        int at;
        LocalDateTime time;
        String item;
        String ref;
        boolean answered;

        String step() {
            return request.stepId();
        }

        boolean undoes() {
            return step().startsWith("undo-");
        }

        @Override
        public String toString() {
            return process.name + "." + step() + (item == null ? "" : "[" + item + "]") + (undoes() ? "(" + ref + ")" : "")
                    + "#" + request.attempt();
        }
    }

    static final class Work {
        AProcess process;
        String step;
        String execution;
        String item;
        String token;
        LocalDateTime time;
        boolean live = true;
        AProcess child;

        String name() {
            return process.name + "." + step + (item == null ? "" : "[" + item + "]") + "=" + token;
        }
    }

    record Undo(String step, String token, LocalDateTime asked, int at) {
    }

    final EngineAtWork node;
    final GeneratedCase c;
    final String run;
    final List<String> trace = new ArrayList<>();
    final List<Problem> problems = new ArrayList<>();
    final List<AProcess> processes = new ArrayList<>();
    final List<Task> tasks = new ArrayList<>();
    final List<Work> works = new ArrayList<>();
    int tokens;

    PlayedCase(EngineAtWork node, GeneratedCase c) {
        this.node = node;
        this.c = c;
        this.run = "z" + (++runs);
    }

    // ── what is written down ──

    void problem(String kind, String what) {
        synchronized (tasks) {
            problems.add(new Problem(kind, what));
            trace.add("!! " + kind + ": " + what);
        }
    }

    void note(String what) {
        synchronized (tasks) {
            trace.add(what);
        }
    }

    void did(AProcess p, String step, StepExecution execution, String item, String token) {
        synchronized (tasks) {
            var work = new Work();
            work.process = p;
            work.step = step;
            work.execution = execution.getId();
            work.item = item;
            work.token = token;
            work.time = execution.getFinishedAt();
            works.add(work);
        }
    }

    // ── what there is ──

    record At(AProcess p, StepExecution e) {
        @Override
        public String toString() {
            return p.name + "." + e.getStepId() + (e.isIteration() ? "[" + e.getItemIndex() + "]" : "") + " (" + e.getStatus() + ")";
        }
    }

    List<AProcess> in(ProcessStatus... status) {
        var wanted = List.of(status);
        return processes.stream().filter(p -> p.id != null && wanted.contains(p.status)).toList();
    }

    List<At> executions(StepExecutionStatus... status) {
        var wanted = List.of(status);
        return processes.stream().flatMap(p -> p.steps.stream().filter(e -> !e.isSuperseded() && wanted.contains(e.getStatus()))
                .sorted(Comparator.comparing((StepExecution e) -> e.getStepId()).thenComparing(e -> e.getItemIndex() == null ? -1 : e.getItemIndex()))
                .map(e -> new At(p, e))).toList();
    }

    static String itemOf(StepExecution e) {
        return e.getItemIndex() == null ? null : String.valueOf((char) ('A' + e.getItemIndex()));
    }

    AProcess processOf(String id) {
        for (var p : processes) {
            if (id.equals(p.id)) {
                return p;
            }
        }
        var process = node.get(ProcessRepository.class).findById(id).orElseThrow();
        var key = process.getBusinessKey();
        for (var p : processes) {
            if (p.id == null && p.key.equals(key)) {
                p.id = id;
                return p;
            }
        }
        if (!process.getWorkflowDefinitionId().startsWith(run + "-k")) {
            return null;
        }
        var execution = key.substring("parent:".length()).replaceAll("#.*", "");
        var above = node.get(StepExecutionRepository.class).findById(execution).orElseThrow();
        var child = new AProcess();
        child.parent = processOf(above.getProcessId());
        child.parentStep = above.getStepId();
        child.parentExecution = execution;
        child.id = id;
        child.key = key;
        child.flow = c.kids.get(Integer.parseInt(process.getWorkflowDefinitionId().substring((run + "-k").length())));
        child.name = child.parent.name + "/" + above.getStepId() + (above.isIteration() ? "[" + above.getItemIndex() + "]" : "")
                + (key.contains("#") ? key.substring(key.indexOf('#')) : "");
        child.born = trace.size();
        processes.add(child);
        return child;
    }

    void settle() {
        node.settle();
    }

    /** A child that failed is history once its parent is over, or has started another. What is still being undone is not over. */
    static boolean isOver(AProcess p) {
        if (p.status != ProcessStatus.CANCELLED && p.steps.stream().anyMatch(e -> e.getStepId().startsWith("undo-") && !e.isSuperseded()
                && (e.getStatus() == StepExecutionStatus.PENDING || e.getStatus() == StepExecutionStatus.AWAITING_RETRY))) {
            return false;
        }
        return OVER.contains(p.status) || p.parent == null && p.status == ProcessStatus.ERROR && p.retries > 1 && p.childUndoesItself
                || p.parent != null && p.status == ProcessStatus.ERROR && isOver(p.parent);
    }

    static String state(AProcess p) {
        return p.steps.stream().filter(e -> !e.isSuperseded()).map(e -> e.getStepId() + (e.isIteration() ? "[" + e.getItemIndex() + "]" : "")
                + "=" + e.getStatus()).toList().toString();
    }

    AProcess lastChildOf(AProcess p, StepExecution e) {
        return processes.stream().filter(child -> child.parent == p && child.parentExecution.equals(e.getId()))
                .max(Comparator.comparingInt(child -> child.key.contains("#") ? Integer.parseInt(child.key.substring(child.key.indexOf('#') + 1)) : 1))
                .orElse(null);
    }

    boolean atWork(Task task) {
        if (task.answered) {
            return false;
        }
        var e = task.process.steps.stream().filter(x -> x.getId().equals(task.request.taskExecutionId())).findFirst().orElse(null);
        return e != null && (e.getStatus() == StepExecutionStatus.PENDING || e.getStatus() == StepExecutionStatus.RUNNING)
                && !e.isSuperseded() && isTheLastOf(task);
    }

    boolean isTheLastOf(Task task) {
        return tasks.stream().noneMatch(other -> other.at > task.at && other.request.taskExecutionId().equals(task.request.taskExecutionId()));
    }

    String story() {
        var text = new StringBuilder();
        for (int i = 0; i < c.kids.size(); i++) {
            text.append(c.kids.get(i).render("k" + i, "k")).append("---\n");
        }
        for (int i = 0; i < c.flows.size(); i++) {
            text.append(c.flows.get(i).render("f" + i, "k")).append("---\n");
        }
        for (var start : c.starts) {
            var picks = new StringBuilder();
            c.flows.get(start.flow() % c.flows.size()).choices.forEach(n -> picks.append(" pick").append(n).append('=')
                    .append((start.picks() >> (n % 16) & 1) == 0 ? "x" : "y"));
            text.append("# ").append(start.flow() % c.flows.size()).append(picks).append(" undo=").append(start.undo() ? "yes" : "no").append('\n');
        }
        trace.forEach(line -> text.append(line).append('\n'));
        for (var p : processes) {
            text.append(p.name).append(' ').append(p.status).append(' ').append(state(p)).append('\n');
        }
        return text.toString().replace(run + "-", "");
    }
}
