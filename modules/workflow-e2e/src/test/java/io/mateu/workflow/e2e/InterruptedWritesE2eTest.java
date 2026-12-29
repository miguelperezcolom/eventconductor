package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.out.mongo.MongoOutboxRelay;
import io.mateu.workflow.security.AuthorizationContext;
import org.aopalliance.intercept.MethodInterceptor;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Takes the database away at <b>every</b> write of an operation, one run per write, and expects each run to end as the
 * one nothing interrupted. MongoDB has no transaction around an operation (a standalone server has none to offer), so
 * whatever was stored before the cut must be enough to finish the rest: by the outbox relay, and by the caller making
 * the same request again when it was told that it failed.
 *
 * <p>Only with {@code -De2e.persistence=mongo}: a memory store does not go away and come back. To reproduce one cut:
 * {@code -De2e.cut.scenario="retry a step" -De2e.cut.at=7}. To run a third of the cuts of each: {@code -De2e.cut.part=1/3}.
 */
@EnabledIfSystemProperty(named = "e2e.persistence", matches = "mongo")
@Import(InterruptedWritesE2eTest.CutOff.class)
class InterruptedWritesE2eTest extends AbstractE2eTest {

    /** Fails the write a countdown reaches, and every one after it until the database is back. */
    @TestConfiguration
    static class CutOff {

        private static final Set<String> WRITES = Set.of("execute", "insert", "save", "remove", "updateFirst",
                "updateMulti", "upsert", "findAndModify", "findAndReplace", "findAndRemove");

        /** Its lease is what frees a process a node held when it lost the database: minutes no test can wait. */
        private static boolean ofTheProcessMutex(Object[] arguments) {
            return Arrays.asList(arguments).contains("ec_process_lock");
        }

        static final AtomicInteger writes = new AtomicInteger();
        static volatile int cutAt;
        /** Only the operation under test is cut, not the engine's own scans, which come when they come. */
        static volatile Thread caller;

        static void at(int write) {
            writes.set(0);
            caller = Thread.currentThread();
            cutAt = write;
        }

        static void back() {
            cutAt = 0;
        }

        @Bean
        static BeanPostProcessor cutOffWrites() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof MongoTemplate)) {
                        return bean;
                    }
                    var cut = new ProxyFactory(bean);
                    cut.setProxyTargetClass(true);
                    cut.addAdvice((MethodInterceptor) call -> {
                        if (Thread.currentThread() == caller && WRITES.contains(call.getMethod().getName())
                                && !ofTheProcessMutex(call.getArguments())) {
                            int write = writes.incrementAndGet();
                            if (cutAt > 0 && write >= cutAt) {
                                throw new DataAccessResourceFailureException("the database went away");
                            }
                        }
                        return call.proceed();
                    });
                    return cut.getProxy();
                }
            };
        }
    }

    @Autowired ProcessOperationsService operations;
    @Autowired MongoOutboxRelay relay;
    @Autowired MongoTemplate mongo;
    @Autowired io.mateu.workflow.application.usecases.lock.ExpireLockLeasesUseCase lockLeases;

    /** What happens to the process {@code key}: set up undisturbed, then the operation that is interrupted. */
    private interface Script {
        void run(InterruptedWritesE2eTest test, String key);
    }

    private record Scenario(String name, String definition, List<Variable> variables, Script behaviors, Script setUp,
                            Script operation) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static final Script NOTHING = (test, key) -> { };
    private static final AuthorizationContext OPERATOR = AuthorizationContext.SYSTEM;

    private String id(String key) {
        return process(key).getId();
    }

    private static Script on(String step, TestWorker.Behavior behavior) {
        return (test, key) -> test.worker.on(step, behavior);
    }

    private static Script all(Script... scripts) {
        return (test, key) -> List.of(scripts).forEach(script -> script.run(test, key));
    }

    /** The worker answering, later, the step it left in flight. */
    private void answer(String key, String step) {
        var execution = steps(key).stream().filter(s -> step.equals(s.getStepId()) && !s.isSuperseded()).findFirst().orElseThrow();
        updateStepExecutionUseCase.handle(new io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand(
                execution.getId(), List.of(), "", StepExecutionStatus.COMPLETED, false, execution.getDispatchCount(), null, false, null));
    }

    private void start(String key, String definition, List<Variable> variables) {
        processUpstreamEventUseCase.handle(new io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand(
                new io.mateu.workflow.dtos.events.integration.ProcessCreationRequested(definition, key, variables.stream()
                        .map(v -> new io.mateu.workflow.dtos.Variable(v.name(), v.value())).toList())));
    }

    static Stream<Scenario> scenarios() {
        var deferB = on("b", TestWorker.deferForever());
        var failB = on("b", TestWorker.failThenSucceed(1));
        var rooms = List.of(new Variable("rooms", "[\"101\",\"102\",\"103\"]"));
        var none = List.<Variable>of();
        var only = System.getProperty("e2e.cut.scenario", "");
        return Stream.of(
                started("a straight flow", "ops-linear", none, NOTHING),
                started("a chain of CONTINUE_AS_NEW runs", "can-counter",
                        List.of(new Variable("count", "0"), new Variable("customer", "c-1")),
                        on("tick", (request, callback, n) -> callback.complete(List.of(new Variable("count", String.valueOf(n)))))),
                started("a child that completes", "parent-flow", none, NOTHING),
                started("a child that fails", "parent-flow", none, on("child-work", TestWorker.fail())),
                started("a child run again after a failure", "parent-retry", none, on("child-work", TestWorker.failThenSucceed(1))),
                started("a saga that rolls back", "compensation-cascade", none, on("c", TestWorker.fail())),
                started("a saga whose compensation reports and whose fallback runs", "undo-own-output", none, all(
                        on("base", TestWorker.succeed(new Variable("ticket", "base-1"))),
                        on("extra", TestWorker.succeed(new Variable("ticket", "extra-1"))),
                        on("undo-extra", TestWorker.succeed(new Variable("refund", "R-1"))),
                        on("undo-base", TestWorker.fail()), on("pay", TestWorker.fail()))),
                started("a loop of two steps rolled back", "undo-many-passes", none, all(
                        on("base", TestWorker.succeed(new Variable("ticket", "base"))),
                        on("extra", TestWorker.succeed(new Variable("ticket", "extra"))),
                        // Told by what the process holds, not by how often it is asked: a delivery can come twice.
                        on("check", (request, callback, n) -> callback.complete(List.of(new Variable("again",
                                request.variables().stream().anyMatch(v -> v.name().equals("again")) ? "no" : "yes")))),
                        on("pay", TestWorker.fail()))),
                started("a saga undone by transformations", "undo-engine-steps", none, all(
                        on("base", TestWorker.succeed(new Variable("ticket", "base-1"))),
                        on("extra", TestWorker.succeed(new Variable("ticket", "extra-1"))),
                        on("other", TestWorker.succeed(new Variable("ticket", "none"))),
                        on("pay", TestWorker.fail()))),
                started("a group that recovers", "step-group", none, on("confirm", TestWorker.fail())),
                started("a forEach", "foreach-rooms", rooms, NOTHING),
                started("a forEach rolled back", "foreach-rooms", rooms, on("confirm", TestWorker.fail())),
                started("an END that compensates", "end-compensate", rooms,
                        on("ask", TestWorker.succeed(new Variable("decision", "cancel")))),
                started("a transformation", "count-up", List.of(new Variable("count", "1")), NOTHING),
                new Scenario("cancel", "ops-linear", none, deferB, NOTHING, (t, key) -> t.operations.cancel(t.id(key), OPERATOR)),
                new Scenario("cancel with a child", "parent-flow", none, on("child-work", TestWorker.deferForever()), NOTHING,
                        (t, key) -> t.operations.cancel(t.id(key), OPERATOR)),
                new Scenario("retry a failed process", "ops-linear", none, failB, NOTHING,
                        (t, key) -> t.operations.retry(t.id(key), OPERATOR)),
                new Scenario("retry a cancelled process", "ops-linear", none,
                        on("b", (request, callback, n) -> { if (n > 1) callback.complete(); }),
                        (t, key) -> t.operations.cancel(t.id(key), OPERATOR),
                        (t, key) -> t.operations.retry(t.id(key), OPERATOR)),
                new Scenario("retry a step", "ops-linear", none, failB, NOTHING,
                        (t, key) -> t.operations.retryStep(t.id(key), t.step(key, "b").getId(), OPERATOR)),
                new Scenario("retry from a step", "ops-linear", none, failB, NOTHING,
                        (t, key) -> t.operations.retryFromStep(t.id(key), "a", "test", OPERATOR)),
                new Scenario("restart", "ops-linear", none, failB, NOTHING,
                        (t, key) -> t.operations.restart(t.id(key), OPERATOR)),
                new Scenario("restart a process that changed its variables", "count-up", List.of(new Variable("count", "1")),
                        on("work", TestWorker.failThenSucceed(1)), NOTHING, (t, key) -> t.operations.restart(t.id(key), OPERATOR)),
                new Scenario("cancel a saga that is rolling back", "compensation-cascade", none,
                        all(on("c", TestWorker.fail()), on("comp-b", TestWorker.deferForever())), NOTHING,
                        (t, key) -> t.operations.cancel(t.id(key), OPERATOR)),
                new Scenario("complete a step by hand", "ops-linear", none, on("b", TestWorker.fail()), NOTHING,
                        (t, key) -> t.operations.completeStep(t.id(key), t.step(key, "b").getId(),
                                List.of(new Variable("by", "hand")), "test", OPERATOR)),
                new Scenario("set variables", "ops-linear", none, deferB, NOTHING,
                        (t, key) -> t.operations.setVariables(t.id(key), List.of(new Variable("note", "x")), List.of(), "test", OPERATOR)),
                new Scenario("pause", "ops-linear", none, deferB, NOTHING, (t, key) -> t.operations.pause(t.id(key), OPERATOR)),
                new Scenario("resume", "ops-linear", none, deferB, all((t, key) -> t.operations.pause(t.id(key), OPERATOR),
                        (t, key) -> t.answer(key, "b")), (t, key) -> t.operations.resume(t.id(key), OPERATOR)),
                new Scenario("the next holder of a process lock", "process-lock-serialization",
                        List.of(new Variable("bookingId", "BOOKING")),
                        on("pwork", (request, callback, n) -> { if (n > 1) callback.complete(); }),
                        (t, key) -> t.start(key + "-next", "process-lock-serialization", List.of(new Variable("bookingId", key))),
                        (t, key) -> t.answer(key, "pwork")))
                .filter(scenario -> only.isBlank() || only.equals(scenario.name()));
    }

    private static Scenario started(String name, String definition, List<Variable> variables, Script behaviors) {
        return new Scenario(name, definition, variables, behaviors, null, null);
    }

    @AfterEach
    void databaseBack() {
        CutOff.back();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void endsAsIfNothingHadHappenedWhereverTheDatabaseGoesAway(Scenario scenario) {
        var expected = run(scenario, 0);
        int writes = operationWrites;
        assertThat(writes).isPositive();
        var broken = new ArrayList<String>();
        int only = Integer.getInteger("e2e.cut.at", 0);
        var part = System.getProperty("e2e.cut.part", "1/1").split("/");
        for (int cut = 1; cut <= writes; cut++) {
            if (only > 0 ? cut != only : cut % Integer.parseInt(part[1]) != Integer.parseInt(part[0]) - 1) {
                continue;
            }
            var ended = run(scenario, cut);
            if (!Objects.equals(ended, expected)) {
                broken.add("cut at write " + cut + " of " + writes + ":\n    " + ended);
            }
        }
        assertThat(broken).as("%s, undisturbed:\n    %s", scenario, expected).isEmpty();
    }

    private int operationWrites;

    private String run(Scenario scenario, int cut) {
        CutOff.back();
        var key = "cut-" + scenario.name().replace(' ', '-') + "-" + cut;
        worker.clear();
        answers.clear();
        worker.answerThrough(answers);
        scenario.behaviors().run(this, key);
        // BOOKING stands for a value of this run's own: a lock key two runs would otherwise share.
        var variables = scenario.variables().stream()
                .map(v -> "BOOKING".equals(v.value()) ? new Variable(v.name(), key) : v).toList();
        Runnable operation = () -> start(key, scenario.definition(), variables);
        if (scenario.operation() != null) {
            operation.run();
            answerEverything();
            scenario.setUp().run(this, key);
            answerEverything();
            operation = () -> scenario.operation().run(this, key);
        }
        CutOff.at(cut);
        untilItIsTaken(operation);
        answerEverything();
        CutOff.back();
        operationWrites = CutOff.writes.get();
        relay(key);
        var ended = describe(key);
        // Hundreds of runs: left there, every read of the next ones would scan them.
        List.of("ec_process", "ec_step_execution").forEach(c -> mongo.getCollection(c).deleteMany(new Document()));
        return ended;
    }

    /** What the worker has to answer. It runs in another process: it answers on its own, and again when told it failed. */
    private final java.util.Queue<Runnable> answers = new java.util.concurrent.ConcurrentLinkedQueue<>();

    private void answerEverything() {
        for (var answer = answers.poll(); answer != null; answer = answers.poll()) {
            untilItIsTaken(answer);
        }
    }

    /** Told it failed, the caller asks again, with the database back. */
    private void untilItIsTaken(Runnable request) {
        for (int time = 0; time < 3 && attempt(request); time++) {
            CutOff.back();
        }
    }

    /** Whether the caller was told that the operation failed. One that is no longer possible is not a failure. */
    private boolean attempt(Runnable operation) {
        try {
            operation.run();
            return false;
        } catch (ProcessOperationsService.ProcessStateConflictException done) {
            return false;
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Lets the grace periods of everything left behind run out, and the relay deliver it, until nothing is left and
     * no step of the runs under {@code key} waits for its retry.
     */
    private void relay(String key) {
        var past = new Date(0);
        var staged = new Document("outboxStaged.0", new Document("$exists", true));
        var pending = new Document("status", "Pending");
        // The engine's own threads deliver too, and the reads below are not one: an event whose handler stages the next
        // one between two of them is seen in neither. Quiet is what stays so.
        int quiet = 0;
        for (long until = System.nanoTime() + 5_000_000_000L; System.nanoTime() < until; ) {
            for (var collection : List.of("ec_process", "ec_step_execution")) {
                mongo.getCollection(collection).updateMany(staged,
                        new Document("$set", new Document("outboxStaged.$[].createdAt", past)));
            }
            mongo.getCollection("ec_outbox").updateMany(pending, new Document("$set", new Document("claimUntil", past)));
            relay.runOnce();
            // The engine's scan that wakes whoever was handed a lock and not told.
            lockLeases.handle();
            answerEverything();
            boolean retrying = runs(key).stream().flatMap(run -> stepExecutionRepository.findByProcess(run).stream())
                    .anyMatch(step -> step.getStatus() == StepExecutionStatus.AWAITING_RETRY);
            // The engine's own relay runs too: what it delivers may reach the worker after the answers given above.
            // In the order an event moves, from its document to the outbox: a retry the engine's own scheduler has just
            // started is still being delivered, and asked the other way round it can be seen in neither.
            if (!retrying && mongo.getCollection("ec_process").countDocuments(staged) == 0
                    && mongo.getCollection("ec_step_execution").countDocuments(staged) == 0
                    && mongo.getCollection("ec_outbox").countDocuments(pending) == 0
                    && answers.isEmpty()) {
                if (++quiet == 5) {
                    return;
                }
            } else {
                quiet = 0;
            }
            if (retrying || quiet > 0) {
                java.util.concurrent.locks.LockSupport.parkNanos(20_000_000);
            }
        }
    }

    /** The runs under the key, and their children. */
    private List<Process> runs(String key) {
        var runs = new ArrayList<Process>(processRepository.findAllByBusinessKey(key));
        runs.addAll(processRepository.findAllByBusinessKey(key + "-next"));
        for (int i = 0; i < runs.size(); i++) {
            for (var step : stepExecutionRepository.findByProcess(runs.get(i))) {
                for (int n = 1; n <= 3; n++) {
                    runs.addAll(processRepository.findAllByBusinessKey("parent:" + step.getId() + (n == 1 ? "" : "#" + n)));
                }
            }
        }
        return runs;
    }

    /**
     * Every run under the key and its children: status, variables and where each step ended. Not the worker's calls: a
     * dispatch whose delivery was cut is delivered again (at least once). Events parked as undeliverable are shown.
     */
    private String describe(String key) {
        var parked = mongo.getCollection("ec_outbox").countDocuments();
        mongo.getCollection("ec_outbox").deleteMany(new Document());
        return runs(key).stream().map(this::describe).collect(Collectors.joining("\n    "))
                + (parked == 0 ? "" : "\n    events left undelivered: " + parked);
    }

    private String describe(Process run) {
        return run.getWorkflowDefinitionId() + " " + run.getStatus()
                + (run.getStatus() == ProcessStatus.PAUSED ? "" : " " + run.getCompletionPercentage() + "%")
                + " " + run.getVariables().stream().filter(v -> !v.name().startsWith("__") && !"bookingId".equals(v.name()))
                        .map(v -> v.name() + "=" + v.value()).sorted().toList()
                + " " + stepExecutionRepository.findByProcess(run).stream()
                        .sorted(java.util.Comparator.comparing(StepExecution::getStepId).thenComparing(StepExecution::getIteration)
                                .thenComparing(s -> s.getItemIndex() == null ? -1 : s.getItemIndex())
                                .thenComparing(s -> s.getStatus().name()))
                        .map(s -> s.getStepId() + (s.getItemIndex() == null ? "" : "[" + s.getItemIndex() + "]") + "=" + s.getStatus())
                        .toList().toString()
                        // The END that asked for the rollback, stored after its process: rolled back all the same,
                        // the run may end with that END recorded as not reached.
                        .replace("cancelled=CANCELLED", "cancelled=COMPLETED");
    }
}
