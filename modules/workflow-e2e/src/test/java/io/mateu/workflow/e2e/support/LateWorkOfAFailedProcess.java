package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.LockService;
import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A process failed, and let its locks go; work of it that has a compensation is still at a worker, or is reported done
 * when the rollback is over. It is undone, and under the locks it was done under.
 */
public interface LateWorkOfAFailedProcess extends OnEveryStore {

    // ── the rollback of a process that had already given its lock up ──

    String ONE_PER_BOOKING = """
            id: one-per-booking
            name: one process per booking, two things at once
            version: 1
            processLock: { name: booking, key: bookingId }
            steps:
              - {id: start, type: START, name: s}
              - {id: fork, type: FORK, name: f, preconditionStepId: start}
              - {id: pay, type: ACTION, name: p, topic: w, retries: 0, compensable: true, compensationStepId: refund, preconditionStepId: fork}
              - {id: book, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: fork}
              - {id: join, type: JOIN, name: j, preconditions: [{stepId: pay}, {stepId: book}]}
              - {id: end, type: END, name: e, preconditionStepId: join}
              - {id: refund, type: ACTION, name: r, topic: w}
            """;

    String ONE_IN_THE_SECTION = """
            id: one-per-booking
            name: a section for the booking, two things at once inside
            version: 1
            steps:
              - {id: start, type: START, name: s}
              - {id: lock, type: LOCK, name: l, lockName: ops, lockKey: bookingId, preconditionStepId: start}
              - {id: fork, type: FORK, name: f, preconditionStepId: lock}
              - {id: pay, type: ACTION, name: p, topic: w, retries: 0, compensable: true, compensationStepId: refund, preconditionStepId: fork}
              - {id: book, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: fork}
              - {id: join, type: JOIN, name: j, preconditions: [{stepId: pay}, {stepId: book}]}
              - {id: unlock, type: UNLOCK, name: u, lockName: ops, lockKey: bookingId, preconditionStepId: join}
              - {id: end, type: END, name: e, preconditionStepId: unlock}
              - {id: refund, type: ACTION, name: r, topic: w}
            """;

    @Test
    default void theRefundOfWhatWasPaidBeforeTheFailureKeepsTheProcessLock() {
        theRefundIsNotMadeWhileTheNextOneWorks(ONE_PER_BOOKING);
    }

    @Test
    default void theRefundOfWhatIsPaidAfterTheFailureWaitsForTheProcessLock() {
        theNextOneGoesInAndTheRefundWaitsForIt(ONE_PER_BOOKING);
    }

    @Test
    default void theRefundOfWhatWasPaidBeforeTheFailureKeepsTheSection() {
        theRefundIsNotMadeWhileTheNextOneWorks(ONE_IN_THE_SECTION);
    }

    @Test
    default void theRefundOfWhatIsPaidAfterTheFailureWaitsForTheSection() {
        theNextOneGoesInAndTheRefundWaitsForIt(ONE_IN_THE_SECTION);
    }

    private void theRefundIsNotMadeWhileTheNextOneWorks(String flow) {
        deploy(flow);
        var atWork = answersByHand("pay", "book", "refund");
        start("one-per-booking", "A");
        awaitAtWork(atWork, "A", "pay");
        awaitAtWork(atWork, "A", "book");
        answer(atWork, "A", "pay");
        await().atMost(SOON).until(() -> stepOf("A", "pay").getStatus() == StepExecutionStatus.COMPLETED);
        atWork.get("A/book").fail("no rooms");
        awaitIs("A", ProcessStatus.ERROR);
        start("one-per-booking", "B");
        awaitAtWork(atWork, "A", "refund");
        pause(1500);
        assertThat(atWork.keySet()).as("at a worker while A's payment is being refunded")
                .doesNotContain("B/pay", "B/book");
        answer(atWork, "A", "refund");
        awaitIs("A", ProcessStatus.COMPENSATED);
        answer(atWork, "B", "pay");
        answer(atWork, "B", "book");
        awaitIs("B", ProcessStatus.COMPLETED);
        nobodyHasALock();
    }

    /** A failed process lets its lock go though a worker still pays for it; what was paid is refunded under the lock. */
    private void theNextOneGoesInAndTheRefundWaitsForIt(String flow) {
        deploy(flow);
        var atWork = answersByHand("pay", "book", "refund");
        start("one-per-booking", "A");
        awaitAtWork(atWork, "A", "pay");
        awaitAtWork(atWork, "A", "book");
        atWork.get("A/book").fail("no rooms");
        awaitIs("A", ProcessStatus.ERROR);
        start("one-per-booking", "B");
        awaitAtWork(atWork, "B", "book");
        answer(atWork, "A", "pay");
        await().atMost(SOON).untilAsserted(() -> assertThat(logOf("A")).anyMatch(line -> line.contains("The rollback waits for lock")));
        pause(500);
        assertThat(atWork.keySet()).as("at a worker while B has the lock").doesNotContain("A/refund");
        answer(atWork, "B", "pay");
        answer(atWork, "B", "book");
        awaitIs("B", ProcessStatus.COMPLETED);
        answer(atWork, "A", "refund");
        awaitIs("A", ProcessStatus.COMPENSATED);
        assertThat(asked("refund")).isEqualTo(1);
        nobodyHasALock();
    }

    /** Whoever comes next does not depend on a worker that never answers. */
    @Test
    default void aWorkerThatNeverAnswersDoesNotHoldUpTheNextOne() {
        deploy(ONE_PER_BOOKING);
        var atWork = answersByHand("pay", "book");
        start("one-per-booking", "A");
        awaitAtWork(atWork, "A", "pay");
        awaitAtWork(atWork, "A", "book");
        atWork.get("A/book").fail("no rooms");
        awaitIs("A", ProcessStatus.ERROR);
        start("one-per-booking", "B");
        answer(atWork, "B", "pay");
        answer(atWork, "B", "book");
        awaitIs("B", ProcessStatus.COMPLETED);
        nobodyHasALock();
    }

    // ── work that is reported done once the rollback is over ──

    private static String twoPayments(boolean section) {
        return """
                id: two-payments
                name: two payments and a booking at once
                version: 1
                %s
                steps:
                  - {id: start, type: START, name: s}
                  %s
                  - {id: fork, type: FORK, name: f, preconditionStepId: %s}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, compensable: true, compensationStepId: refund, preconditionStepId: fork}
                  - {id: tax, type: ACTION, name: t, topic: w, retries: 0, compensable: true, compensationStepId: untax, preconditionStepId: fork}
                  - {id: book, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: fork}
                  - {id: join, type: JOIN, name: j, preconditions: [{stepId: pay}, {stepId: tax}, {stepId: book}]}
                  - {id: end, type: END, name: e, preconditionStepId: join}
                  - {id: refund, type: ACTION, name: r, topic: w}
                  - {id: untax, type: ACTION, name: u, topic: w}
                """.formatted(section ? "" : "processLock: { name: booking, key: bookingId }",
                section ? "- {id: lock, type: LOCK, name: l, lockName: ops, lockKey: bookingId, preconditionStepId: start}" : "",
                section ? "lock" : "start");
    }

    @Test
    default void whatIsUndoneAfterTheRollbackWaitsForTheProcessLock() {
        whatIsUndoneAfterTheRollbackWaitsForTheLock(false);
    }

    @Test
    default void whatIsUndoneAfterTheRollbackWaitsForTheLockOfItsSection() {
        whatIsUndoneAfterTheRollbackWaitsForTheLock(true);
    }

    /** A is rolled back and lets B in; the tax it had been told to drop turns out to be paid while B works. */
    private void whatIsUndoneAfterTheRollbackWaitsForTheLock(boolean section) {
        deploy(twoPayments(section));
        var atWork = answersByHand("pay", "tax", "book", "refund", "untax");
        start("two-payments", "A");
        awaitAtWork(atWork, "A", "tax");
        answer(atWork, "A", "pay");
        await().atMost(SOON).until(() -> stepOf("A", "pay").getStatus() == StepExecutionStatus.COMPLETED);
        awaitAtWork(atWork, "A", "book");
        atWork.get("A/book").fail("no rooms");
        answer(atWork, "A", "refund");
        awaitIs("A", ProcessStatus.COMPENSATED);
        start("two-payments", "B");
        awaitAtWork(atWork, "B", "book");

        answer(atWork, "A", "tax");
        awaitIs("A", ProcessStatus.ERROR);
        pause(1000);
        assertThat(atWork.keySet()).as("at a worker while B has the lock").doesNotContain("A/untax");
        assertThat(logOf("A")).anyMatch(line -> line.contains("The rollback waits for lock"));

        answer(atWork, "B", "pay");
        answer(atWork, "B", "tax");
        answer(atWork, "B", "book");
        awaitIs("B", ProcessStatus.COMPLETED);
        answer(atWork, "A", "untax");
        awaitIs("A", ProcessStatus.COMPENSATED);
        nobodyHasALock();
    }

    // ── two locks taken at once, on parallel branches ──

    /** Processes that start together and take the same two locks at once all get them, one after another. */
    @Test
    default void processesThatStartTogetherDoNotWaitForEachOther() throws InterruptedException {
        deploy(twoLocks("fork"));
        startTogetherAndAllEnd(15, "two-locks");
    }

    /** Six processes at a time, of these definitions in turn. */
    private void startTogetherAndAllEnd(int rounds, String... definitions) throws InterruptedException {
        for (var step : List.of("pay", "book")) {
            worker().on(step, (request, callback, n) -> callback.complete());
        }
        for (int round = 0; round < rounds; round++) {
            var keys = new java.util.ArrayList<String>();
            var threads = new java.util.ArrayList<Thread>();
            for (int i = 0; i < 6; i++) {
                var key = "R" + round + "-" + i;
                var definition = definitions[i % definitions.length];
                keys.add(key);
                threads.add(Thread.ofPlatform().start(() -> start(definition, key)));
            }
            for (var thread : threads) {
                thread.join();
            }
            keys.forEach(key -> awaitIs(key, ProcessStatus.COMPLETED));
        }
        nobodyHasALock();
    }

    /** The same, when an UNLOCK of another lock starts with them, between the two. */
    @Test
    default void anUnlockThatStartsWithTwoLocksDoesNotSeparateThem() throws InterruptedException {
        deploy(twoLocks("fork"));
        deploy("""
                id: three-branches
                name: lets go of one lock and takes two others at once
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: own, type: LOCK, name: o, lockName: own, lockKey: businessKey, preconditionStepId: start}
                  - {id: fork, type: FORK, name: f, preconditionStepId: own}
                  - {id: lock1, type: LOCK, name: a, lockName: ops, lockKey: bookingId, preconditionStepId: fork}
                  - {id: free, type: UNLOCK, name: u, lockName: own, lockKey: businessKey, preconditionStepId: fork}
                  - {id: lock2, type: LOCK, name: b, lockName: hotel, lockKey: bookingId, preconditionStepId: fork}
                  - {id: both, type: JOIN, name: j, preconditions: [{stepId: lock1}, {stepId: free}, {stepId: lock2}]}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, preconditionStepId: both}
                  - {id: end, type: END, name: e, preconditionStepId: pay}
                """);
        startTogetherAndAllEnd(40, "three-branches", "two-locks");
    }

    /** The second lock comes after another step of its branch: the rollback does not ask for it before the first. */
    @Test
    default void aRollbackDoesNotTakeTheLockItsFlowTakesLaterWhileItWaitsForTheFirst() {
        deploy(twoLocks("before").replace("  - {id: both,",
                "  - {id: before, type: ACTION, name: c, topic: w, retries: 0, preconditionStepId: fork}\n  - {id: both,"));
        var atWork = answersByHand("pay", "book", "before");
        start("two-locks", "A");
        answer(atWork, "A", "before");
        awaitAtWork(atWork, "A", "pay");
        awaitAtWork(atWork, "A", "book");
        atWork.remove("A/book").fail("no rooms");
        awaitIs("A", ProcessStatus.ERROR);
        start("two-locks", "B");
        await().atMost(SOON).until(() -> stepOf("B", "lock1").getStatus() == StepExecutionStatus.COMPLETED);
        answer(atWork, "A", "pay");
        await().atMost(SOON).untilAsserted(() -> assertThat(logOf("A")).anyMatch(line -> line.contains("The rollback waits for lock")));
        answer(atWork, "B", "before"); // B asks for the second lock now
        answer(atWork, "B", "pay");
        answer(atWork, "B", "book");
        awaitIs("B", ProcessStatus.COMPLETED);
        awaitIs("A", ProcessStatus.COMPENSATED);
        assertThat(asked("refund")).isEqualTo(1);
        nobodyHasALock();
    }

    /** With {@code second} fork the two locks are taken at once; with lock1, one after the other. */
    private static String twoLocks(String second) {
        return """
                id: two-locks
                name: two locks, then two things at once
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: fork, type: FORK, name: f, preconditionStepId: start}
                  - {id: lock1, type: LOCK, name: a, lockName: ops, lockKey: bookingId, preconditionStepId: fork}
                  - {id: lock2, type: LOCK, name: b, lockName: hotel, lockKey: bookingId, preconditionStepId: %s}
                  - {id: both, type: JOIN, name: j, preconditions: [{stepId: lock1}, {stepId: lock2}]}
                  - {id: inside, type: FORK, name: g, preconditionStepId: both}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, compensable: true, compensationStepId: refund, preconditionStepId: inside}
                  - {id: book, type: ACTION, name: q, topic: w, retries: 0, preconditionStepId: inside}
                  - {id: join, type: JOIN, name: k, preconditions: [{stepId: pay}, {stepId: book}]}
                  - {id: free1, type: UNLOCK, name: u, lockName: ops, lockKey: bookingId, preconditionStepId: join}
                  - {id: free2, type: UNLOCK, name: v, lockName: hotel, lockKey: bookingId, preconditionStepId: free1}
                  - {id: end, type: END, name: e, preconditionStepId: free2}
                  - {id: refund, type: ACTION, name: r, topic: w}
                """.formatted(second);
    }

    private static String onlyOneLock(String id, String lock, String task) {
        return """
                id: %s
                name: only one lock
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: lock, type: LOCK, name: l, lockName: %s, lockKey: bookingId, preconditionStepId: start}
                  - {id: %s, type: ACTION, name: t, topic: w, retries: 0, preconditionStepId: lock}
                  - {id: leave, type: UNLOCK, name: u, lockName: %s, lockKey: bookingId, preconditionStepId: %s}
                  - {id: end, type: END, name: e, preconditionStepId: leave}
                """.formatted(id, lock, task, lock, task);
    }

    @Test
    default void aRollbackAndTheNextOneDoNotWaitForEachOtherWhenTheLocksAreTakenAtOnce() {
        aRollbackAndTheNextOneBothGetTheirLocks("fork", "ops");
    }

    @Test
    default void aRollbackAndTheNextOneDoNotWaitForEachOtherWhenTheSecondLockIsBusy() {
        aRollbackAndTheNextOneBothGetTheirLocks("fork", "hotel");
    }

    @Test
    default void aRollbackAndTheNextOneDoNotWaitForEachOtherWhenOneLockIsTakenInsideTheOther() {
        aRollbackAndTheNextOneBothGetTheirLocks("lock1", "ops");
    }

    @Test
    default void aRollbackAndTheNextOneDoNotWaitForEachOtherWhenTheInnerLockIsBusy() {
        aRollbackAndTheNextOneBothGetTheirLocks("lock1", "hotel");
    }

    /** A pays after it failed, and C has one of the locks A needs to undo it. B, the same as A, comes behind. */
    private void aRollbackAndTheNextOneBothGetTheirLocks(String second, String busy) {
        deploy(twoLocks(second));
        deploy(onlyOneLock("only-one", busy, "alone"));
        var atWork = answersByHand("pay", "book", "alone");
        start("two-locks", "A");
        awaitAtWork(atWork, "A", "pay");
        awaitAtWork(atWork, "A", "book");
        atWork.remove("A/book").fail("no rooms");
        awaitIs("A", ProcessStatus.ERROR);
        start("only-one", "C");
        awaitAtWork(atWork, "C", "alone");
        answer(atWork, "A", "pay");
        await().atMost(SOON).untilAsserted(() -> assertThat(logOf("A")).anyMatch(line -> line.contains("The rollback waits for lock")));
        start("two-locks", "B");
        await().atMost(SOON).until(() -> stepOf("B", "lock1").getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        pause(500);
        assertThat(asked("refund")).as("refunded while C has a lock it is made under").isZero();
        answer(atWork, "C", "alone");
        awaitIs("C", ProcessStatus.COMPLETED);
        awaitIs("A", ProcessStatus.COMPENSATED);
        answer(atWork, "B", "pay");
        answer(atWork, "B", "book");
        awaitIs("B", ProcessStatus.COMPLETED);
        assertThat(asked("refund")).isEqualTo(1);
        nobodyHasALock();
    }

    // ── started over with its locks in hand ──

    /** One that keeps its locks for its operator, started over, lets go of its section before it queues. */
    @Test
    default void aProcessStartedOverDoesNotQueueWithALockInItsHands() {
        deploy("""
                id: desk-then-hotel
                name: the desk, then the hotel, then two things at once
                version: 1
                processLock: { name: own, key: businessKey, holdOnError: true }
                steps:
                  - {id: start, type: START, name: s}
                  - {id: desk, type: LOCK, name: d, lockName: ops, lockKey: bookingId, preconditionStepId: start}
                  - {id: hotel, type: LOCK, name: h, lockName: hotel, lockKey: bookingId, preconditionStepId: desk}
                  - {id: first, type: UNLOCK, name: f, lockName: ops, lockKey: bookingId, preconditionStepId: hotel}
                  - {id: fork, type: FORK, name: k, preconditionStepId: first}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, compensable: true, compensationStepId: refund, preconditionStepId: fork}
                  - {id: book, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: fork}
                  - {id: join, type: JOIN, name: j, preconditions: [{stepId: pay}, {stepId: book}]}
                  - {id: second, type: UNLOCK, name: g, lockName: hotel, lockKey: bookingId, preconditionStepId: join}
                  - {id: end, type: END, name: e, preconditionStepId: second}
                  - {id: refund, type: ACTION, name: r, topic: w}
                """);
        var atWork = answersByHand("pay", "book");
        start("desk-then-hotel", "A");
        awaitAtWork(atWork, "A", "pay");
        awaitAtWork(atWork, "A", "book");
        start("desk-then-hotel", "B");
        await().atMost(SOON).until(() -> stepOf("B", "hotel").getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        atWork.remove("A/book").fail("no rooms");
        awaitIs("A", ProcessStatus.ERROR);
        atWork.keySet().removeIf(task -> task.startsWith("A/"));
        operations().restart(processOf("A").getId(), BOB);
        await().atMost(SOON).untilAsserted(() -> {
            atWork.values().removeIf(callback -> {
                callback.complete();
                return true;
            });
            assertThat(List.of(processOf("A").getStatus(), processOf("B").getStatus())).containsOnly(ProcessStatus.COMPLETED);
        });
        nobodyHasALock();
    }

    private List<String> logOf(String key) {
        return node().getBean(LogMessageRepository.class).findByProcessId(processOf(key).getId()).stream()
                .map(line -> String.valueOf(line.getMessage())).toList();
    }

    // ── a cancelled process in which an iteration ends late ──

    private void anIterationEndsLate(boolean cancelled) {
        deploy("""
                id: two-rooms
                name: two rooms at once
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: room, type: ACTION, name: r, topic: w, retries: 0, forEach: { items: "['A', 'B']", as: item, onIterationFailure: failFast }, compensable: true, compensationStepId: free, preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: room}
                  - {id: free, type: ACTION, name: f, topic: w}
                """);
        var rooms = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        worker().on("room", (request, callback, n) -> rooms.add(callback));
        start("two-rooms", "A");
        await().atMost(SOON).until(() -> rooms.size() == 2);
        rooms.get(0).fail("no rooms");
        awaitIs("A", ProcessStatus.ERROR);
        if (cancelled) {
            cancel("A");
        }
        rooms.get(1).complete();
        pause(3000);
        var open = node().getBean(StepExecutionRepository.class).findByProcessId(processOf("A").getId()).stream()
                .filter(e -> !e.getStatus().isTerminal()).map(e -> e.getStepId() + "=" + e.getStatus()).toList();
        assertThat(open).as("steps still open in a process that is " + processOf("A").getStatus()).isEmpty();
    }

    @Test
    default void theIterationThatEndsLateIsUndone() {
        anIterationEndsLate(false);
        awaitIs("A", ProcessStatus.COMPENSATED);
    }

    @Test
    default void nothingStaysOpenInACancelledProcess() {
        anIterationEndsLate(true);
    }

    // ── work beside a section ──

    /** One branch pays in a section; {@code beside} is a branch of its own, outside it or not, and compensable. */
    private static String paysInASectionBeside(String id, String beside) {
        return """
                id: %s
                name: pays in a section, with something else beside it
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: fork, type: FORK, name: f, preconditionStepId: start}
                  - {id: lock, type: LOCK, name: l, lockName: ops, lockKey: bookingId, preconditionStepId: fork}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, preconditionStepId: lock}
                  - {id: unlock, type: UNLOCK, name: u, lockName: ops, lockKey: bookingId, preconditionStepId: pay}
                  - %s
                  - {id: join, type: JOIN, name: j, preconditions: [{stepId: unlock}, {stepId: beside}]}
                  - {id: end, type: END, name: e, preconditionStepId: join}
                  - {id: undo, type: ACTION, name: r, topic: w}
                """.formatted(id, beside);
    }

    /** What a worker did outside the section is undone whoever is inside. */
    @Test
    default void workOutsideTheSectionIsUndoneWithoutItsLock() {
        deploy(paysInASectionBeside("pays-beside-a-job", BESIDE));
        var atWork = answersByHand("pay", "beside");
        start("pays-beside-a-job", "A");
        awaitAtWork(atWork, "A", "pay");
        awaitAtWork(atWork, "A", "beside");
        atWork.get("A/pay").fail("no money");
        awaitIs("A", ProcessStatus.ERROR);
        start("pays-beside-a-job", "B");
        awaitAtWork(atWork, "B", "pay");
        // done after all, it is undone, and B's section has nothing to do with that either
        answer(atWork, "A", "beside");
        awaitIs("A", ProcessStatus.COMPENSATED);
        answer(atWork, "B", "pay");
        answer(atWork, "B", "beside");
        awaitIs("B", ProcessStatus.COMPLETED);
        nobodyHasALock();
    }

    String BESIDE = "{id: beside, type: ACTION, name: x, topic: w, retries: 0, compensable: true, compensationStepId: undo,"
            + " preconditionStepId: fork}";

    // ── a process that fails while it queues ──

    /** It never went into the section: whoever is behind it does. */
    @Test
    default void aProcessThatFailsInTheQueueLeavesIt() {
        failsInTheQueue("");
    }

    /** The same, when it keeps the lock it has for its operator. */
    @Test
    default void aProcessThatFailsInTheQueueLeavesItAndKeepsTheLockItHas() {
        failsInTheQueue("processLock: { name: booking, key: businessKey, holdOnError: true }");
    }

    private void failsInTheQueue(String has) {
        deploy(paysInASectionBeside("pays-beside-a-job", BESIDE).replace("steps:", has + "\nsteps:")
                .replace("- {id: join", "- {id: third, type: ACTION, name: t, topic: w, retries: 0, preconditionStepId: fork}\n  - {id: join")
                .replace("{stepId: beside}]", "{stepId: beside}, {stepId: third}]"));
        var atWork = answersByHand("pay", "beside", "third");
        start("pays-beside-a-job", "H");
        awaitAtWork(atWork, "H", "pay");
        start("pays-beside-a-job", "A");
        awaitAtWork(atWork, "A", "beside");
        awaitAtWork(atWork, "A", "third");
        await().atMost(SOON).until(() -> stepOf("A", "lock").getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        atWork.remove("A/third").fail("boom");
        awaitIs("A", ProcessStatus.ERROR);
        start("pays-beside-a-job", "R");
        await().atMost(SOON).until(() -> stepOf("R", "lock").getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        pause(500);
        answer(atWork, "H", "pay");
        awaitAtWork(atWork, "R", "pay");
        assertThat(atWork.keySet()).doesNotContain("A/pay");
        var locks = node().getBean(LockService.class);
        assertThat(locks.heldBy(processOf("A").getId())).extracting(LockService.Held::lockName)
                .isEqualTo(has.isEmpty() ? List.of() : List.of("booking"));

        // picked up, it queues again
        operations().retry(processOf("A").getId(), BOB);
        awaitAtWork(atWork, "A", "third");
        answer(atWork, "R", "pay");
        awaitAtWork(atWork, "A", "pay");
        for (var key : List.of("H", "R", "A")) {
            answer(atWork, key, "beside");
            answer(atWork, key, "third");
        }
        answer(atWork, "A", "pay");
        for (var key : List.of("H", "R", "A")) {
            awaitIs(key, ProcessStatus.COMPLETED);
        }
        nobodyHasALock();
    }

    // ── a rollback that is given its lock under the name of a LOCK step ──

    /**
     * Retried while another process has the lock, a process queues for it with its LOCK step. It goes on another way,
     * to an END that undoes it: the step is cancelled, and the place in the queue is the rollback's.
     */
    @Test
    default void aRollbackTakesThePlaceInTheQueueOfTheStepItCancelled() {
        deploy(twoLocksInAGroup("""
                  - {id: hotel, type: LOCK, name: h, lockName: hotel, lockKey: bookingId, group: both, preconditionStepId: desk}
                  - {id: book, type: ACTION, name: b, topic: w, retries: 0, group: both, preconditionStepId: hotel}
                """));
        deploy(deskThenHotel("work-at-the-desk"));
        var atWork = answersByHand("book", "instead", "pay", "first", "second");
        failsInsideBoth(atWork, "work-at-the-desk", "desk");
        answer(atWork, "B", "first");
        awaitAtWork(atWork, "B", "second"); // it has let go of the desk, and has the hotel
        retriedItPaysAndIsUndone(atWork);
        answer(atWork, "B", "second");
        awaitIs("B", ProcessStatus.COMPLETED);
        awaitIs("A", ProcessStatus.COMPENSATED);
        assertThat(asked("refund")).isEqualTo(1);
        nobodyHasALock();
    }

    /** It waits for one of two locks its flow takes at once and is given the other: it keeps it, or the next one takes it and waits behind it for the first. */
    @Test
    default void aRollbackKeepsTheOneOfItsLocksTakenAtOnceThatIsGivenToItFirst() {
        deploy(twoLocksInAGroup("""
                  - {id: hotel, type: LOCK, name: h, lockName: hotel, lockKey: bookingId, group: both, preconditionStepId: fork}
                  - {id: join, type: JOIN, name: j, group: both, preconditions: [{stepId: desk}, {stepId: hotel}]}
                  - {id: book, type: ACTION, name: b, topic: w, retries: 0, group: both, preconditionStepId: join}
                """));
        deploy(onlyOneLock("only-the-desk", "ops", "first"));
        deploy(onlyOneLock("only-the-hotel", "hotel", "third"));
        deploy(twoLocks("fork"));
        var atWork = answersByHand("book", "instead", "pay", "first", "third");
        failsInsideBoth(atWork, "only-the-desk", "lock");
        awaitAtWork(atWork, "B", "first"); // it has the desk
        start("only-the-hotel", "C");
        awaitAtWork(atWork, "C", "third");
        retriedItPaysAndIsUndone(atWork);
        start("two-locks", "D");
        await().atMost(SOON).until(() -> stepOf("D", "lock2").getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        answer(atWork, "C", "third"); // the hotel is A's turn
        awaitIs("C", ProcessStatus.COMPLETED);
        answer(atWork, "B", "first");
        awaitIs("B", ProcessStatus.COMPLETED);
        awaitIs("A", ProcessStatus.COMPENSATED);
        answer(atWork, "D", "pay");
        answer(atWork, "D", "book");
        awaitIs("D", ProcessStatus.COMPLETED);
        assertThat(asked("refund")).isEqualTo(1);
        nobodyHasALock();
    }

    /** Books under two locks in a group that does something else instead when it fails; then pays, and is undone. */
    private static String twoLocksInAGroup(String inside) {
        return """
                id: books-or-something-else
                name: books, or does something else, and is undone
                version: 1
                groups:
                  - {id: both, name: g, onError: instead}
                steps:
                  - {id: start, type: START, name: s}
                  - {id: fork, type: FORK, name: f, group: both, preconditionStepId: start}
                  - {id: desk, type: LOCK, name: d, lockName: ops, lockKey: bookingId, group: both, preconditionStepId: fork}
                %s  - {id: leaveDesk, type: UNLOCK, name: l, lockName: ops, lockKey: bookingId, group: both, preconditionStepId: book}
                  - {id: leaveHotel, type: UNLOCK, name: m, lockName: hotel, lockKey: bookingId, group: both, preconditionStepId: leaveDesk}
                  - {id: instead, type: ACTION, name: i, topic: w, retries: 0}
                  - {id: either, type: JOIN, name: x, joinType: XOR, preconditions: [{stepId: leaveHotel}, {stepId: instead}]}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, compensable: true, compensationStepId: refund, preconditionStepId: either}
                  - {id: undone, type: END, name: e, compensate: true, preconditionStepId: pay}
                  - {id: refund, type: ACTION, name: r, topic: w}
                """.formatted(inside);
    }

    private static String deskThenHotel(String id) {
        return """
                id: %s
                name: the desk and the hotel
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: desk, type: LOCK, name: d, lockName: ops, lockKey: bookingId, preconditionStepId: start}
                  - {id: hotel, type: LOCK, name: h, lockName: hotel, lockKey: bookingId, preconditionStepId: desk}
                  - {id: first, type: ACTION, name: a, topic: w, retries: 0, preconditionStepId: hotel}
                  - {id: leave, type: UNLOCK, name: l, lockName: ops, lockKey: bookingId, preconditionStepId: first}
                  - {id: second, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: leave}
                  - {id: leaveHotel, type: UNLOCK, name: m, lockName: hotel, lockKey: bookingId, preconditionStepId: second}
                  - {id: end, type: END, name: e, preconditionStepId: leaveHotel}
                """.formatted(id);
    }

    private void failsInsideBoth(java.util.Map<String, TestWorker.WorkerCallback> atWork, String next, String waitsAt) {
        start("books-or-something-else", "A");
        awaitAtWork(atWork, "A", "book");
        start(next, "B");
        await().atMost(SOON).until(() -> stepOf("B", waitsAt).getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        atWork.get("A/book").fail("no rooms");
        awaitAtWork(atWork, "A", "instead");
        atWork.remove("A/instead").fail("nor anything else");
        awaitIs("A", ProcessStatus.ERROR);
    }

    private void retriedItPaysAndIsUndone(java.util.Map<String, TestWorker.WorkerCallback> atWork) {
        operations().retry(processOf("A").getId(), BOB);
        answer(atWork, "A", "instead");
        answer(atWork, "A", "pay");
        await().atMost(SOON).untilAsserted(() -> assertThat(logOf("A")).anyMatch(line -> line.contains("The rollback waits for lock")));
        assertThat(asked("refund")).isZero();
    }

    // ── the watcher of the leases ──

    /** The node that let the lock go died before it told the rollback that waited for it: the watcher does. */
    @Test
    default void theWatcherOfTheLeasesTellsARollbackThatItHasItsLock() {
        deploy(twoPayments(false));
        var atWork = answersByHand("pay", "tax", "book", "refund", "untax");
        start("two-payments", "A");
        awaitAtWork(atWork, "A", "tax");
        awaitAtWork(atWork, "A", "book");
        answer(atWork, "A", "pay");
        await().atMost(SOON).until(() -> stepOf("A", "pay").getStatus() == StepExecutionStatus.COMPLETED);
        atWork.get("A/book").fail("no rooms");
        answer(atWork, "A", "refund");
        awaitIs("A", ProcessStatus.COMPENSATED);
        start("two-payments", "B");
        awaitAtWork(atWork, "B", "book");
        answer(atWork, "A", "tax");
        awaitIs("A", ProcessStatus.ERROR);
        await().atMost(SOON).untilAsserted(() -> assertThat(logOf("A")).anyMatch(line -> line.contains("The rollback waits for lock")));
        assertThat(node().getBean(LockService.class).release("booking", "B-1", processOf("B").getId())).isPresent();
        pause(500);
        assertThat(atWork.keySet()).as("nobody told it").doesNotContain("A/untax");
        try {
            io.mateu.workflow.time.EngineClock.set(java.time.Clock.offset(io.mateu.workflow.time.EngineClock.system(),
                    java.time.Duration.ofHours(1)));
            node().getBean(io.mateu.workflow.application.usecases.lock.ExpireLockLeasesUseCase.class).handle();
            awaitAtWork(atWork, "A", "untax");
        } finally {
            io.mateu.workflow.time.EngineClock.reset();
        }
        answer(atWork, "A", "untax");
        awaitIs("A", ProcessStatus.COMPENSATED);
        assertThat(asked("untax")).isEqualTo(1);
        assertThat(asked("refund")).isEqualTo(1);
    }

    private long asked(String step) {
        return worker().received().stream().filter(task -> task.stepId().equals(step)).count();
    }
}
