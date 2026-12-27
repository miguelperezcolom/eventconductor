package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessUseCase;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessUseCase;
import io.mateu.workflow.application.usecases.stepexecution.retry.RetryStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.retry.RetryStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A process stops inside LOCK … UNLOCK, which gives its lock to the next one, and an operator picks it up again: by
 * whichever door, it does not go on inside the section without the lock. Run on each kind of store.
 */
public interface RetryInsideALock {

    Duration SOON = Duration.ofSeconds(20);
    AuthorizationContext BOB = new AuthorizationContext("bob", List.of(), List.of());

    ConfigurableApplicationContext node();

    // ── the section, held by B while A is picked up ──

    String SECTION = """
            id: lock-retry
            name: two tasks inside a section
            version: 1
            steps:
              - {id: start, type: START, name: s}
              - {id: lock, type: LOCK, name: l, lockName: ops, lockKey: bookingId, preconditionStepId: start}
              - {id: one, type: ACTION, name: o, topic: w, retries: 0, preconditionStepId: lock}
              - {id: two, type: ACTION, name: t, topic: w, retries: 0, preconditionStepId: one}
              - {id: unlock, type: UNLOCK, name: u, lockName: ops, lockKey: bookingId, preconditionStepId: two}
              - {id: end, type: END, name: e, preconditionStepId: unlock}
            """;

    /** A failed at {@code step} and B, for the same booking, is at its worker inside the section. */
    default Map<String, TestWorker.WorkerCallback> aFailedAndBIsInside(String step) {
        deploy(SECTION);
        var atWork = answersByHand("one", "two");
        worker().on(step, TestWorker.fail());
        start("lock-retry", "A");
        if (step.equals("two")) {
            answer(atWork, "A", "one");
        }
        awaitIs("A", ProcessStatus.ERROR);
        atWork.putAll(answersByHand(atWork, "one", "two"));
        start("lock-retry", "B");
        awaitAtWork(atWork, "B", "one");
        return atWork;
    }

    /** A waits at its LOCK, says why, and goes on with {@code next} once B has let go; {@code one} does not run again. */
    default void aWaitsForB(Map<String, TestWorker.WorkerCallback> atWork, String next) {
        await().atMost(SOON).until(() -> processOf("A").getStatus() == ProcessStatus.RUNNING
                && stepOf("A", "lock").getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        pause(500);
        assertThat(atWork).as("A's work, with the lock in B's hands").doesNotContainKey("A/" + next);
        assertThat(stepOf("A", next).getStatus()).isEqualTo(StepExecutionStatus.CREATED);
        assertThat(io.mateu.workflow.infra.in.monitoring.ProcessGraphProjection.reasonFor(stepOf("A", "lock"), null, null))
                .isEqualTo("Waiting to take its lock again: the process gave it up when it stopped");
        answer(atWork, "B", "one");
        answer(atWork, "B", "two");
        awaitIs("B", ProcessStatus.COMPLETED);
        awaitAtWork(atWork, "A", next);
        answer(atWork, "A", next);
        if (next.equals("one")) {
            answer(atWork, "A", "two");
        }
        awaitIs("A", ProcessStatus.COMPLETED);
        nobodyHasALock();
    }

    @Test
    default void theRetryOfTheProcessWaitsForTheLock() {
        var atWork = aFailedAndBIsInside("two");
        node().getBean(RetryProcessUseCase.class).handle(new RetryProcessCommand(processOf("A").getId()));
        aWaitsForB(atWork, "two");
        assertThat(worker().received().stream().filter(task -> task.processId().equals(processOf("A").getId())
                && task.stepId().equals("one"))).as("what had completed inside the section").hasSize(1);
    }

    @Test
    default void theRetryOfAStepWaitsForTheLock() {
        var atWork = aFailedAndBIsInside("one");
        node().getBean(RetryStepExecutionUseCase.class).handle(new RetryStepExecutionCommand(stepOf("A", "one").getId()));
        aWaitsForB(atWork, "one");
    }

    @Test
    default void whatFollowsAStepCompletedByHandWaitsForTheLock() {
        var atWork = aFailedAndBIsInside("one");
        operations().completeStep(processOf("A").getId(), stepOf("A", "one").getId(), List.of(), "done by phone", BOB);
        aWaitsForB(atWork, "two");
    }

    @Test
    default void theLockStepsThemselvesAreNotCompletedByHand() {
        var atWork = aFailedAndBIsInside("one");
        node().getBean(RetryProcessUseCase.class).handle(new RetryProcessCommand(processOf("A").getId()));
        await().atMost(SOON).until(() -> stepOf("A", "lock").getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        for (var id : List.of("lock", "unlock")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> operations().completeStep(processOf("A").getId(),
                    stepOf("A", id).getId(), List.of(), "let it in", BOB)).as(id).isInstanceOf(RuntimeException.class);
        }
        aWaitsForB(atWork, "one");
    }

    /** Cancelled inside the section, retried, cancelled again while it waits for the lock, and retried again. */
    @Test
    default void aCancelledProcessWaitsForTheLockOnEveryRetry() {
        deploy(SECTION);
        var atWork = answersByHand("one", "two");
        start("lock-retry", "A");
        answer(atWork, "A", "one");
        awaitAtWork(atWork, "A", "two");
        atWork.clear();
        cancel("A");
        start("lock-retry", "B");
        awaitAtWork(atWork, "B", "one");
        retry("A");
        await().atMost(SOON).until(() -> stepOf("A", "lock").getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        cancel("A");
        retry("A");
        aWaitsForB(atWork, "two");
    }

    @Test
    default void theLockIsTakenAtOnceWhenItIsFree() {
        deploy(SECTION);
        var atWork = answersByHand("one");
        worker().on("two", TestWorker.failThenSucceed(1));
        start("lock-retry", "A");
        answer(atWork, "A", "one");
        awaitIs("A", ProcessStatus.ERROR);
        retry("A");
        awaitIs("A", ProcessStatus.COMPLETED);
        nobodyHasALock();
    }

    /** Retried together, as a batch does: they go through one at a time. */
    @Test
    default void manyRetriedAtOnceGoInOneByOne() {
        deploy(SECTION);
        worker().on("two", TestWorker.fail());
        var keys = List.of("m1", "m2", "m3", "m4", "m5");
        for (var key : keys) {
            start("lock-retry", key);
            awaitIs(key, ProcessStatus.ERROR);
        }
        var inside = new AtomicInteger();
        var together = new CopyOnWriteArrayList<Integer>();
        var later = Executors.newCachedThreadPool();
        worker().on("two", (request, callback, n) -> {
            together.add(inside.incrementAndGet());
            later.execute(() -> {
                pause(150);
                inside.decrementAndGet();
                callback.complete();
            });
        });
        var retries = keys.stream().map(key -> CompletableFuture.runAsync(() -> retry(key), later)).toList();
        retries.forEach(CompletableFuture::join);
        keys.forEach(key -> awaitIs(key, ProcessStatus.COMPLETED));
        assertThat(together).hasSize(5).containsOnly(1);
        nobodyHasALock();
    }

    // ── more than one lock ──

    /** The outer lock is taken before the inner one, as the flow does, so the process that has the outer gets the inner. */
    @Test
    default void nestedLocksAreTakenInTheOrderOfTheFlow() {
        deploy("""
                id: lock-nested
                name: a section inside another
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: inner, type: LOCK, name: i, lockName: room, lockKey: bookingId, preconditionStepId: before}
                  - {id: outer, type: LOCK, name: o, lockName: hotel, lockKey: bookingId, preconditionStepId: start}
                  - {id: before, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: outer}
                  - {id: work, type: ACTION, name: w, topic: w, retries: 0, preconditionStepId: inner}
                  - {id: end, type: END, name: e, preconditionStepId: work}
                """);
        worker().on("work", TestWorker.fail());
        start("lock-nested", "A");
        awaitIs("A", ProcessStatus.ERROR);
        var atWork = answersByHand("before", "work");
        start("lock-nested", "B");
        awaitAtWork(atWork, "B", "before");
        retry("A");
        await().atMost(SOON).until(() -> stepOf("A", "outer").getStatus() == StepExecutionStatus.WAITING_ON_LOCK
                && stepOf("A", "inner").getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        answer(atWork, "B", "before");
        answer(atWork, "B", "work");
        awaitIs("B", ProcessStatus.COMPLETED);
        answer(atWork, "A", "work");
        awaitIs("A", ProcessStatus.COMPLETED);
        nobodyHasALock();
    }

    String ALSO_THE_PROCESS = """
            id: lock-both
            name: one process per booking, and a section for the hotel
            version: 1
            processLock: { name: booking, key: bookingId%s }
            steps:
              - {id: start, type: START, name: s}
              - {id: before, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: start}
              - {id: lock, type: LOCK, name: l, lockName: hotel, lockKey: hotel, preconditionStepId: before}
              - {id: work, type: ACTION, name: w, topic: w, retries: 0, preconditionStepId: lock}
              - {id: end, type: END, name: e, preconditionStepId: work}
            """;

    /** Queued for its processLock, it does not hold the section's lock: the process it waits for needs it. */
    default void theProcessLockGoesFirst(java.util.function.Consumer<String> pickUp) {
        deploy(ALSO_THE_PROCESS.formatted(""));
        worker().on("work", TestWorker.fail());
        start("lock-both", "A");
        awaitIs("A", ProcessStatus.ERROR);
        var atWork = answersByHand("before", "work");
        start("lock-both", "B");
        awaitAtWork(atWork, "B", "before");
        pickUp.accept("A");
        await().atMost(SOON).until(() -> processOf("A").getStatus() == ProcessStatus.RUNNING);
        answer(atWork, "B", "before");
        answer(atWork, "B", "work");
        awaitIs("B", ProcessStatus.COMPLETED);
        answer(atWork, "A", "work");
        awaitIs("A", ProcessStatus.COMPLETED);
        nobodyHasALock();
    }

    @Test
    default void aRetryTakesTheProcessLockFirst() {
        theProcessLockGoesFirst(this::retry);
    }

    @Test
    default void aRetryFromAStepTakesTheProcessLockFirst() {
        theProcessLockGoesFirst(key -> operations().retryFromStep(processOf(key).getId(), "work", "again", BOB));
    }

    /** With holdOnError the failed process kept its locks: it goes on at once, and the next one still waits. */
    @Test
    default void aProcessThatKeptItsLocksGoesOnWithThem() {
        deploy(ALSO_THE_PROCESS.formatted(", holdOnError: true"));
        worker().on("work", TestWorker.fail());
        start("lock-both", "A");
        awaitIs("A", ProcessStatus.ERROR);
        start("lock-both", "B");
        var atWork = answersByHand("work");
        retry("A");
        awaitAtWork(atWork, "A", "work");
        assertThat(stepOf("B", "before").getStatus()).isEqualTo(StepExecutionStatus.CREATED);
        answer(atWork, "A", "work");
        answer(atWork, "B", "work");
        awaitIs("A", ProcessStatus.COMPLETED);
        awaitIs("B", ProcessStatus.COMPLETED);
        nobodyHasALock();
    }

    // ── a branch that was inside, and another that failed ──

    String BRANCHES = """
            id: lock-branch
            name: a branch inside a section and another outside
            version: 1
            steps:
              - {id: start, type: START, name: s}
              - {id: fork, type: FORK, name: f, preconditionStepId: start}
              - {id: lock, type: LOCK, name: l, lockName: ops, lockKey: bookingId, preconditionStepId: fork}
              - {id: one, type: ACTION, name: o, topic: w, retries: 0, preconditionStepId: lock}
              - {id: two, type: ACTION, name: t, topic: w, retries: 0, preconditionStepId: one}
              - {id: unlock, type: UNLOCK, name: u, lockName: ops, lockKey: bookingId, preconditionStepId: two}
              - {id: pay, type: ACTION, name: p, topic: w, retries: 0, preconditionStepId: fork}
              - {id: join, type: JOIN, name: j, preconditionStepIds: [unlock, pay]}
              - {id: end, type: END, name: e, preconditionStepId: join}
            """;

    /** The branch inside the section goes on when the failure of the other one is settled: not without the lock. */
    default void theOtherBranchWaitsForTheLock(java.util.function.Consumer<String> pickUp) {
        deploy(BRANCHES);
        deploy(SECTION);
        var atWork = answersByHand("one", "two");
        worker().on("pay", TestWorker.failThenSucceed(1));
        start("lock-branch", "A");
        awaitAtWork(atWork, "A", "one");
        awaitIs("A", ProcessStatus.ERROR);
        answer(atWork, "A", "one"); // it was at its worker: its answer counts
        start("lock-retry", "B");
        awaitAtWork(atWork, "B", "one");
        pickUp.accept("A");
        await().atMost(SOON).until(() -> stepOf("A", "pay").getStatus() == StepExecutionStatus.COMPLETED);
        aWaitsForB(atWork, "two");
        assertThat(worker().received().stream().filter(task -> task.processId().equals(processOf("A").getId())
                && task.stepId().equals("one"))).hasSize(1);
    }

    @Test
    default void theBranchInsideWaitsWhenTheOtherIsRetried() {
        theOtherBranchWaitsForTheLock(key -> node().getBean(RetryStepExecutionUseCase.class)
                .handle(new RetryStepExecutionCommand(stepOf(key, "pay").getId())));
    }

    @Test
    default void theBranchInsideWaitsWhenTheProcessRunsAgainFromTheOther() {
        theOtherBranchWaitsForTheLock(key -> operations().retryFromStep(processOf(key).getId(), "pay", "again", BOB));
    }

    /** The same lock taken, released and taken again: the first UNLOCK does not close the second section. */
    @Test
    default void aSecondSectionOfTheSameLockIsASectionToo() {
        deploy("""
                id: lock-twice
                name: the same lock twice
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: first, type: LOCK, name: f, lockName: ops, lockKey: bookingId, preconditionStepId: start}
                  - {id: release, type: UNLOCK, name: r, lockName: ops, lockKey: bookingId, preconditionStepId: first}
                  - {id: between, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: release}
                  - {id: lock, type: LOCK, name: l, lockName: ops, lockKey: bookingId, preconditionStepId: between}
                  - {id: two, type: ACTION, name: t, topic: w, retries: 0, preconditionStepId: lock}
                  - {id: unlock, type: UNLOCK, name: u, lockName: ops, lockKey: bookingId, preconditionStepId: two}
                  - {id: end, type: END, name: e, preconditionStepId: unlock}
                """);
        deploy(SECTION);
        worker().on("two", TestWorker.fail());
        start("lock-twice", "A");
        awaitIs("A", ProcessStatus.ERROR);
        var atWork = answersByHand("one", "two");
        start("lock-retry", "B");
        awaitAtWork(atWork, "B", "one");
        retry("A");
        aWaitsForB(atWork, "two");
    }

    // ── sections that overlap ──

    private static String only(String lock) {
        return """
                id: only-%1$s
                name: %1$s and nothing else
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: lock, type: LOCK, name: l, lockName: %1$s, lockKey: bookingId, preconditionStepId: start}
                  - {id: in-%1$s, type: ACTION, name: i, topic: w, retries: 0, preconditionStepId: lock}
                  - {id: unlock, type: UNLOCK, name: u, lockName: %1$s, lockKey: bookingId, preconditionStepId: in-%1$s}
                  - {id: end, type: END, name: e, preconditionStepId: unlock}
                """.formatted(lock);
    }

    private void isInside(Map<String, TestWorker.WorkerCallback> atWork, String key, String lock) {
        deploy(only(lock));
        start("only-" + lock, key);
        awaitAtWork(atWork, key, "in-" + lock);
    }

    /**
     * The first section was closed when the process failed in the second. That one's lock is busy, so the process goes
     * back to its LOCK, and with it to work of the first section: it takes both, or does neither.
     */
    @Test
    default void goingBackIntoASectionThatWasClosedTakesItsLockToo() {
        deploy("""
                id: hand-over-hand
                name: the second lock is taken before the first is released
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: l1, type: LOCK, name: l1, lockName: ops, lockKey: bookingId, preconditionStepId: start}
                  - {id: l2, type: LOCK, name: l2, lockName: hotel, lockKey: bookingId, preconditionStepId: l1}
                  - {id: both, type: ACTION, name: a, topic: w, retries: 0, preconditionStepId: l2}
                  - {id: u1, type: UNLOCK, name: u1, lockName: ops, lockKey: bookingId, preconditionStepId: both}
                  - {id: second, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: u1}
                  - {id: u2, type: UNLOCK, name: u2, lockName: hotel, lockKey: bookingId, preconditionStepId: second}
                  - {id: end, type: END, name: e, preconditionStepId: u2}
                """);
        worker().on("second", TestWorker.failThenSucceed(1));
        start("hand-over-hand", "A");
        awaitIs("A", ProcessStatus.ERROR);
        var atWork = answersByHand("both", "in-ops", "in-hotel");
        isInside(atWork, "C", "hotel");
        isInside(atWork, "D", "ops");
        operations().retryFromStep(processOf("A").getId(), "second", "again", BOB);
        await().atMost(SOON).until(() -> stepOf("A", "l1").getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        answer(atWork, "C", "in-hotel");
        awaitIs("C", ProcessStatus.COMPLETED);
        pause(500);
        assertThat(atWork.keySet()).as("D is inside ops").doesNotContain("A/both");
        answer(atWork, "D", "in-ops");
        answer(atWork, "A", "both");
        awaitIs("A", ProcessStatus.COMPLETED);
        nobodyHasALock();
    }

    /** It goes back to the first of three with the second, which was free, in hand: it lets go of it while it queues. */
    @Test
    default void aLaterLockIsNotKeptWhileItQueuesForAnEarlierOne() {
        deploy("""
                id: three-locks
                name: three sections that overlap
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: l1, type: LOCK, name: l1, lockName: ops, lockKey: bookingId, preconditionStepId: start}
                  - {id: l2, type: LOCK, name: l2, lockName: hotel, lockKey: bookingId, preconditionStepId: l1}
                  - {id: l3, type: LOCK, name: l3, lockName: room, lockKey: bookingId, preconditionStepId: l2}
                  - {id: both, type: ACTION, name: a, topic: w, retries: 0, preconditionStepId: l3}
                  - {id: u1, type: UNLOCK, name: u1, lockName: ops, lockKey: bookingId, preconditionStepId: both}
                  - {id: second, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: u1}
                  - {id: u2, type: UNLOCK, name: u2, lockName: hotel, lockKey: bookingId, preconditionStepId: second}
                  - {id: u3, type: UNLOCK, name: u3, lockName: room, lockKey: bookingId, preconditionStepId: u2}
                  - {id: end, type: END, name: e, preconditionStepId: u3}
                """);
        worker().on("second", TestWorker.failThenSucceed(1));
        start("three-locks", "A");
        awaitIs("A", ProcessStatus.ERROR);
        var atWork = answersByHand("in-ops", "in-room", "in-hotel");
        isInside(atWork, "C", "room");
        isInside(atWork, "D", "ops");
        operations().retryFromStep(processOf("A").getId(), "second", "again", BOB);
        await().atMost(SOON).until(() -> stepOf("A", "l1").getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        isInside(atWork, "E", "hotel"); // what D could be about to ask for
        for (var one : List.of("E/hotel", "D/ops", "C/room")) {
            answer(atWork, one.split("/")[0], "in-" + one.split("/")[1]);
        }
        for (var key : List.of("A", "C", "D", "E")) {
            awaitIs(key, ProcessStatus.COMPLETED);
        }
        nobodyHasALock();
    }

    // ── helpers ──

    default TestWorker worker() {
        return node().getBean(TestWorker.class);
    }

    default ProcessOperationsService operations() {
        return node().getBean(ProcessOperationsService.class);
    }

    default void deploy(String yaml) {
        Definitions.deploy(node().getBean(WorkflowDefinitionRepository.class), yaml);
    }

    default void start(String definition, String key) {
        MongoNodes.start(node(), definition, key, new Variable("bookingId", "B-1"), new Variable("hotel", "H"));
    }

    /** By the operators' door, which tries again when another process got in the way. */
    default void retry(String key) {
        node().getBean(io.mateu.workflow.application.services.CommandDispatcher.class).dispatch(
                new io.mateu.workflow.dtos.events.integration.RetryProcessRequested(processOf(key).getId()));
    }

    default void cancel(String key) {
        node().getBean(CancelProcessUseCase.class).handle(new CancelProcessCommand(processOf(key).getId()));
        awaitIs(key, ProcessStatus.CANCELLED);
    }

    default io.mateu.workflow.domain.aggregates.Process processOf(String key) {
        return node().getBean(ProcessRepository.class).findByBusinessKey(key).orElseThrow();
    }

    default StepExecution stepOf(String key, String stepId) {
        return MongoNodes.step(node(), key, stepId);
    }

    default void awaitIs(String key, ProcessStatus status) {
        await().atMost(SOON).ignoreExceptions().untilAsserted(() -> assertThat(processOf(key).getStatus())
                .as(() -> key + ": " + node().getBean(StepExecutionRepository.class).findByProcessId(processOf(key).getId()).stream()
                        .map(s -> s.getStepId() + "=" + s.getStatus()).toList()).isEqualTo(status));
    }

    /** The tasks of these steps wait at the worker, by {@code <business key>/<step>}, until {@link #answer}. */
    default Map<String, TestWorker.WorkerCallback> answersByHand(String... steps) {
        return answersByHand(new ConcurrentHashMap<>(), steps);
    }

    private Map<String, TestWorker.WorkerCallback> answersByHand(Map<String, TestWorker.WorkerCallback> atWork, String... steps) {
        for (var step : steps) {
            worker().on(step, (request, callback, n) -> atWork.put(node().getBean(ProcessRepository.class)
                    .findById(request.processId()).orElseThrow().getBusinessKey() + "/" + step, callback));
        }
        return atWork;
    }

    default void awaitAtWork(Map<String, TestWorker.WorkerCallback> atWork, String key, String step) {
        await().atMost(SOON).untilAsserted(() -> assertThat(atWork.keySet()).contains(key + "/" + step));
    }

    default void answer(Map<String, TestWorker.WorkerCallback> atWork, String key, String step) {
        awaitAtWork(atWork, key, step);
        atWork.get(key + "/" + step).complete();
    }

    default void nobodyHasALock() {
        var locks = node().getBean(io.mateu.workflow.application.out.LockService.class);
        await().atMost(SOON).untilAsserted(() -> {
            for (var lock : new ArrayList<>(List.of("ops/B-1", "hotel/B-1", "room/B-1", "booking/B-1", "hotel/H"))) {
                var parts = lock.split("/");
                var outcome = locks.tryAcquire(parts[0], parts[1], "nobody");
                locks.releaseAll("nobody");
                assertThat(outcome).as(lock).isEqualTo(io.mateu.workflow.application.out.LockService.Outcome.ACQUIRED);
            }
        });
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
