package io.mateu.workflow.e2e.generated;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.usecases.process.rollback.RollBackProcessUseCase;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessCommand;
import io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.e2e.support.Definitions;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import io.mateu.workflow.infra.in.scheduler.SchedulerPass;
import io.mateu.workflow.time.EngineClock;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Plays one case against the engine, action by action, and says what went wrong. The engine's own state is only read for
 * where each process stopped and which locks are held.
 */
final class CasePlayer extends RulesAtTheEnd {

    private int started;
    private boolean ending;

    CasePlayer(EngineAtWork node, GeneratedCase c) {
        super(node, c);
    }

    // ── the play ──

    List<Problem> play() {
        WorkerAndClock.WORKER.set(this::work);
        try {
            for (int i = 0; i < c.kids.size(); i++) {
                Definitions.deploy(node.get(WorkflowDefinitionRepository.class), c.kids.get(i).render(run + "-k" + i, run + "-k"));
            }
            for (int i = 0; i < c.flows.size(); i++) {
                Definitions.deploy(node.get(WorkflowDefinitionRepository.class), c.flows.get(i).render(run + "-f" + i, run + "-k"));
            }
            startNext();
            look();
            for (var act : c.acts) {
                act(act);
                look();
                if (!problems.isEmpty()) {
                    return problems;
                }
            }
            end();
            if (problems.isEmpty()) {
                judge();
            }
        } catch (RuntimeException e) {
            problem("threw", e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).lines().findFirst().orElse("")
                    + " at " + (e.getStackTrace().length > 0 ? e.getStackTrace()[0] : "?"));
            if (Boolean.getBoolean("generated.stack")) {
                e.printStackTrace();
            }
        } finally {
            WorkerAndClock.WORKER.set(task -> { });
        }
        return problems;
    }

    private void startNext() {
        if (started == c.starts.size()) {
            return;
        }
        int i = started++;
        var start = c.starts.get(i);
        var p = new AProcess();
        p.flow = c.flows.get(start.flow() % c.flows.size());
        p.key = run + "-p" + i;
        p.name = "P" + i;
        var variables = new ArrayList<io.mateu.workflow.dtos.Variable>();
        variables.add(new io.mateu.workflow.dtos.Variable("bookingId", "B-" + run));
        variables.add(new io.mateu.workflow.dtos.Variable("undo", start.undo() ? "yes" : "no"));
        for (int n = 0; n < 40; n++) {
            variables.add(new io.mateu.workflow.dtos.Variable("pick" + n, (start.picks() >> (n % 16) & 1) == 0 ? "x" : "y"));
        }
        synchronized (tasks) {
            processes.add(p);
        }
        note("start " + p.name + " of f" + start.flow() % c.flows.size());
        node.get(ProcessUpstreamEventUseCase.class).handle(new ProcessUpstreamEventCommand(
                new ProcessCreationRequested(run + "-f" + start.flow() % c.flows.size(), p.key, variables)));
    }

    private void act(GeneratedCase.Act act) {
        int a = act.a();
        switch (act.what()) {
            case START -> startNext();
            case ANSWER, FAIL -> pick(tasks.stream().filter(task -> !task.answered).toList(), a)
                    .ifPresent(task -> answer(task, act.what() == GeneratedCase.Do.ANSWER));
            case AGAIN -> pick(tasks.stream().filter(task -> task.answered).toList(), a).ifPresent(task -> answer(task, true));
            case TIME -> toNextDue(Duration.ofDays(1));
            case LONG_TIME -> {
                note("eleven minutes go by");
                var until = EngineClock.instant().plus(Duration.ofMinutes(11));
                while (toNextDue(Duration.between(EngineClock.instant(), until))) {
                    look();
                }
                WorkerAndClock.TIME.to(until);
                passes();
            }
            case MESSAGE -> pick(waitingForAMessage(), a).ifPresent(this::send);
            case RETRY -> pick(stopped(), a).ifPresent(p -> retry(p));
            case RESTART -> pick(stopped(), a).ifPresent(p -> {
                p.reopening = p.flow.steps.keySet();
                p.byHand.clear();
                operate("restart " + p.name, () -> node.get(ProcessOperationsService.class).restart(p.id, BOB));
            });
            case RETRY_STEP -> pick(executions(StepExecutionStatus.ERROR, StepExecutionStatus.TIMEOUT).stream().toList(), a).ifPresent(at -> {
                at.p().cancelledByHand = false;
                operate("retry step " + at, () -> node.get(ProcessOperationsService.class).retryStep(at.p().id, at.e().getId(), BOB));
            });
            case RETRY_FROM -> pick(in(ProcessStatus.ERROR, ProcessStatus.RUNNING, ProcessStatus.PAUSED).stream()
                    .toList(), a)
                    .ifPresent(p -> pick(p.steps.stream().filter(e -> !e.isSuperseded() && !e.isIteration() && e.getStartedAt() != null
                            && !e.getStepId().startsWith("undo-")).sorted(Comparator.comparing(e -> e.getStepId())).toList(), a / 7)
                            .ifPresent(e -> {
                                // A lock that is busy moves the point back to its LOCK, and that to the one before.
                                var again = new LinkedHashSet<>(p.flow.downstream(e.getStepId()));
                                p.flow.lockSteps.keySet().forEach(lock -> again.addAll(p.flow.downstream(lock)));
                                p.reopening = again;
                                p.byHand.removeIf(again::contains);
                                operate("retry " + p.name + " from " + e.getStepId(), () -> node.get(ProcessOperationsService.class)
                                        .retryFromStep(p.id, e.getStepId(), "again", BOB));
                            }));
            case COMPLETE -> pick(executions(StepExecutionStatus.PENDING, StepExecutionStatus.AWAITING_RETRY, StepExecutionStatus.ERROR,
                    StepExecutionStatus.TIMEOUT).stream().filter(at -> !at.e().isContainer() && !at.e().getStepId().startsWith("undo-")).toList(), a).ifPresent(this::completeByHand);
            case CANCEL -> pick(in(ProcessStatus.RUNNING, ProcessStatus.ERROR, ProcessStatus.PAUSED, ProcessStatus.PENDING), a).ifPresent(p -> {
                p.cancelledByHand = true;
                operate("cancel " + p.name, () -> node.get(ProcessOperationsService.class).cancel(p.id, BOB));
            });
            case PAUSE -> pick(in(ProcessStatus.RUNNING), a).ifPresent(p ->
                    operate("pause " + p.name, () -> node.get(ProcessOperationsService.class).pause(p.id, BOB)));
            case RESUME -> pick(in(ProcessStatus.PAUSED), a).ifPresent(p ->
                    operate("resume " + p.name, () -> node.get(ProcessOperationsService.class).resume(p.id, BOB)));
            case ROLL_BACK -> pick(in(ProcessStatus.RUNNING, ProcessStatus.ERROR).stream().filter(p -> p.parent == null).toList(), a).ifPresent(p ->
                    operate("roll back " + p.name, () -> node.get(RollBackProcessUseCase.class).handle(p.id, "asked for")));
            case STEP_OVER -> pick(in(ProcessStatus.values()), a).ifPresent(p ->
                    operate("step over " + p.name, () -> node.get(StepOverProcessUseCase.class).handle(new StepOverProcessCommand(p.id))));
            case TWO_AT_ONCE -> pick(stopped(), a).ifPresent(p -> twoAtOnce(p, a / 7));
            case RESTART_NODE -> {
                if (!node.store.equals("memory")) {
                    note("the node restarts");
                    node.restart();
                }
            }
        }
    }

    /** An operator retries a process while another retries it too, its parent or its child, or cancels it. */
    private void twoAtOnce(AProcess p, int a) {
        var family = stopped().stream().filter(other -> other == p || other.parent == p || p.parent == other).toList();
        var other = family.get(a % family.size());
        var cancels = a / 7 % 3 == 0;
        note("two operators at once:");
        p.cancelledByHand = cancels;
        other.cancelledByHand = cancels && other == p;
        var together = new java.util.concurrent.CyclicBarrier(2);
        var first = java.util.concurrent.CompletableFuture.runAsync(() -> {
            meet(together);
            operate("retry " + p.name, () -> node.get(ProcessOperationsService.class).retry(p.id, BOB));
        });
        var second = java.util.concurrent.CompletableFuture.runAsync(() -> {
            meet(together);
            if (cancels) {
                operate("cancel " + p.name, () -> node.get(ProcessOperationsService.class).cancel(p.id, BOB));
            } else {
                operate("retry " + other.name, () -> node.get(ProcessOperationsService.class).retry(other.id, BOB));
            }
        });
        java.util.concurrent.CompletableFuture.allOf(first, second).join();
    }

    private static void meet(java.util.concurrent.CyclicBarrier together) {
        try {
            together.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<AProcess> stopped() {
        return in(ProcessStatus.ERROR, ProcessStatus.CANCELLED).stream().toList();
    }

    private static <T> java.util.Optional<T> pick(List<T> among, int a) {
        return among.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(among.get(a % among.size()));
    }

    private List<At> waitingForAMessage() {
        return executions(StepExecutionStatus.PENDING).stream().filter(at -> at.e().getStepId().startsWith("msg")).toList();
    }

    private void send(At at) {
        note("message for " + at);
        tick();
        node.get(ProcessUpstreamEventUseCase.class).handle(new ProcessUpstreamEventCommand(
                new MessageReceived("m" + at.e().getStepId().substring(3), node.get(ProcessRepository.class).findById(at.p().id).orElseThrow()
                        .getBusinessKey(), List.of())));
    }

    private boolean retry(AProcess p) {
        p.cancelledByHand = false;
        return operate("retry " + p.name, () -> node.get(ProcessOperationsService.class).retry(p.id, BOB));
    }

    private String refusal;

    private boolean operate(String what, Runnable operation) {
        tick();
        note(what);
        try {
            operation.run();
            return true;
        } catch (ProcessOperationsService.ProcessStateConflictException e) {
            refusal = e.getMessage();
            note("   refused: " + e.getMessage());
            return false;
        }
    }

    private void completeByHand(At at) {
        var token = "h" + (++tokens);
        var done = operate("complete by hand " + at + " " + token, () -> node.get(ProcessOperationsService.class).completeStep(at.p().id,
                at.e().getId(), List.of(new Variable("ref", token)), "by phone", BOB));
        settle();
        var after = node.get(StepExecutionRepository.class).findById(at.e().getId()).orElseThrow();
        if (done && after.getStatus() == StepExecutionStatus.COMPLETED) {
            at.p().byHand.add(at.e().getStepId());
            did(at.p(), at.e().getStepId(), after, at.e().isIteration() ? itemOf(at.e()) : null, token);
        }
    }

    // ── the worker ──

    /** On the engine's thread. */
    private void work(TaskExecutionRequested request) {
        Task task;
        synchronized (tasks) {
            var p = processOf(request.processId());
            if (p == null) {
                return; // of an earlier case
            }
            task = new Task();
            task.request = request;
            task.process = p;
            task.at = trace.size();
            task.time = EngineClock.now();
            var each = p.flow.steps.get(request.stepId());
            task.item = task.undoes() || each.node().kind != GeneratedFlow.Kind.EACH ? null : variable(request, "item");
            task.ref = variable(request, "ref");
            tasks.add(task);
            note("  -> " + task);
            if (!task.undoes()) {
                for (var work : works) {
                    if (work.live && work.process == p && work.step.equals(task.step()) && java.util.Objects.equals(work.item, task.item)) {
                        if (p.reopening.contains(work.step)) {
                            work.live = false;
                        } else {
                            problem("repeated", work.name() + " is done and is asked for again");
                        }
                    }
                }
            }
        }
        if (!ending && c.inline > 0 && dice(task, 1) < c.inline) {
            answer(task, dice(task, 2) >= c.failing);
        }
    }

    /** The same task has the same luck whatever is taken out of the case. */
    private int dice(Task task, int which) {
        return Math.floorMod(new java.util.Random((c.seed * 31 + which) * 31 + (task.process.name + task.step() + task.item + task.request.attempt())
                .hashCode()).nextInt(), 100);
    }

    private static String variable(TaskExecutionRequested request, String name) {
        return request.variables().stream().filter(v -> name.equals(v.name())).map(io.mateu.workflow.dtos.Variable::value).findFirst().orElse(null);
    }

    private void answer(Task task, boolean well) {
        tick();
        var executions = node.get(StepExecutionRepository.class);
        var before = executions.findById(task.request.taskExecutionId()).orElseThrow().getStatus();
        String token;
        synchronized (tasks) {
            task.answered = true;
            token = (task.undoes() ? "u" : "w") + (++tokens);
            note((well ? "done " : "FAILED ") + task + (well && !task.undoes() ? " " + token : ""));
        }
        node.get(UpdateStepExecutionUseCase.class).handle(new UpdateStepExecutionCommand(task.request.taskExecutionId(),
                well && !task.undoes() ? List.of(new Variable("ref", token)) : List.of(), well ? "" : "boom",
                well ? StepExecutionStatus.COMPLETED : StepExecutionStatus.ERROR, false, task.request.attempt(),
                task.request.invocationId(), false, null));
        if (!well) {
            return;
        }
        var after = executions.findById(task.request.taskExecutionId()).orElseThrow();
        var p = task.process;
        if (before == StepExecutionStatus.COMPLETED || after.getStatus() != StepExecutionStatus.COMPLETED) {
            note("   not taken (" + before + ", now " + after.getStatus() + ")");
            return;
        }
        synchronized (tasks) {
            if (task.undoes()) {
                p.undone.add(new Undo(task.step(), task.ref, task.time, task.at));
            } else {
                did(p, task.step(), after, task.item, token);
            }
        }
    }

    // ── time ──

    private static void tick() {
        WorkerAndClock.TIME.to(EngineClock.instant().plusMillis(1));
    }

    private void passes() {
        for (int round = 0; round < 20; round++) {
            node.settle();
            int acted = 0;
            for (var pass : node.context.getBeansOfType(SchedulerPass.class).values()) {
                acted += pass.runOnce();
            }
            node.settle();
            if (acted == 0 || round > 3 && dueNow() == 0) {
                return;
            }
        }
    }

    private long dueNow() {
        return node.get(StepExecutionRepository.class).findDue(EngineClock.now()).stream()
                .filter(e -> processes.stream().anyMatch(p -> e.getProcessId().equals(p.id))).count();
    }

    /** To the next moment something is due, at most {@code within}; false when nothing is. */
    private boolean toNextDue(Duration within) {
        if (within.isNegative() || within.isZero()) {
            return false;
        }
        var now = EngineClock.instant();
        Instant next = null;
        for (var e : node.get(StepExecutionRepository.class).findDue(EngineClock.now().plus(within))) {
            if (e.getDeadlineAt() == null || processes.stream().noneMatch(p -> e.getProcessId().equals(p.id) && p.status != ProcessStatus.PAUSED)) {
                continue;
            }
            var due = e.getDeadlineAt().toInstant(ZoneOffset.UTC).plusMillis(1); // a timeout expires strictly after its limit
            if (!due.isAfter(now)) {
                due = now.plusMillis(1);
            }
            if (next == null || due.isBefore(next)) {
                next = due;
            }
        }
        if (next == null) {
            return false;
        }
        note("time goes by: " + Duration.between(now, next).toMillis() + " ms");
        WorkerAndClock.TIME.to(next);
        passes();
        return true;
    }

    // ── the end: everybody answers well, and an operator retries what failed ──

    private void end() {
        note("── from here everything goes well");
        ending = true;
        while (started < c.starts.size()) {
            startNext();
            look();
        }
        int slow = 0;
        for (int round = 0; round < 500 && problems.isEmpty(); round++) {
            if (processes.stream().allMatch(PlayedCase::isOver)) {
                return;
            }
            boolean moved = false;
            for (var p : in(ProcessStatus.PAUSED)) {
                moved |= operate("resume " + p.name, () -> node.get(ProcessOperationsService.class).resume(p.id, BOB));
                look();
            }
            for (int i = 0; i < tasks.size(); i++) {
                if (atWork(tasks.get(i))) {
                    answer(tasks.get(i), true);
                    look();
                    moved = true;
                }
            }
            for (var at : waitingForAMessage()) {
                send(at);
                look();
                moved = true;
            }
            if (!moved) {
                moved = toNextDue(Duration.ofDays(1));
                look();
            }
            if (moved) {
                slow = 0;
                continue;
            }
            for (var p : in(ProcessStatus.ERROR)) {
                if (p.parent == null && p.retries++ < 8) {
                    if (!retry(p)) {
                        problem("not-retryable", p.name + " stays in ERROR: " + refusal);
                    }
                    look();
                    moved = true;
                    break;
                }
            }
            if (!moved) {
                if (++slow > 3) {
                    break;
                }
                note("nothing moves; sixteen minutes go by");
                WorkerAndClock.TIME.to(EngineClock.instant().plus(Duration.ofMinutes(16)));
                passes();
                look();
            }
        }
        for (var p : processes) {
            if (problems.isEmpty() && !isOver(p)) {
                problem("stuck", p.name + " is " + p.status + " " + state(p));
            }
        }
    }
}
