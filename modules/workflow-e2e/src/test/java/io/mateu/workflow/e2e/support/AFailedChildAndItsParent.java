package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.usecases.process.parentnotify.ChildProcesses;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessUseCase;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * A child process fails, or undoes itself: what its parent does then, and what becomes of both when an operator picks up
 * the child. Its work is done once, and never for a parent that no longer waits for it.
 */
public interface AFailedChildAndItsParent extends OnEveryStore {

    // ── a child that rolls back while its parent's step waits to start another ──

    /** The room turns out to be wrong at the first try, and right at the second. */
    private void aChildThatUndoesItself(int retries, String howItEnds, boolean locked) {
        deploy("""
                id: undoes-itself
                name: takes a room and gives it back when it is not the one
                version: 1
                %s
                steps:
                  - {id: start, type: START, name: s}
                  - {id: take, type: ACTION, name: t, topic: w, retries: 0, compensable: true, compensationStepId: giveBack, preconditionStepId: start}
                  - {id: check, type: ACTION, name: c, topic: w, retries: 0, preconditionStepId: take}
                  - {id: which, type: CHOICE, name: w, preconditionStepId: check}
                  - {id: wrong, type: END, name: x, compensate: true, preconditions: [{stepId: which, expression: "room == 'wrong'"}]}
                  - {id: right, type: END, name: y, preconditions: [{stepId: which, expression: "room == 'right'"}]}
                  - {id: giveBack, type: ACTION, name: g, topic: w}
                """.formatted(locked ? "processLock: { name: booking, key: bookingId }" : ""));
        deploy("""
                id: trip-with-a-room
                name: a trip with a room
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: room, type: PROCESS, name: r, childWorkflowDefinitionId: undoes-itself, retries: %d, preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: room}
                """.formatted(retries));
        var checks = new AtomicInteger();
        worker().on("check", (request, callback, n) -> {
            if (checks.incrementAndGet() > 1) {
                callback.complete(List.of(new io.mateu.workflow.domain.aggregates.Variable("room", "right")));
            } else if (howItEnds.equals("fails")) {
                callback.fail("wrong room");
            } else {
                callback.complete(List.of(new io.mateu.workflow.domain.aggregates.Variable("room", "wrong")));
            }
        });
        var thrown = new CopyOnWriteArrayList<Throwable>();
        try {
            start("trip-with-a-room", "A");
        } catch (RuntimeException e) {
            thrown.add(e);
        }
        if (retries > 0) {
            awaitIs("A", ProcessStatus.COMPLETED);
            assertThat(checks).hasValue(2);
        } else {
            awaitIs("A", ProcessStatus.ERROR);
        }
        pause(2000);
        assertThat(thrown).as("what whoever started it was told").isEmpty();
        assertThat(setAside()).as("events set aside as impossible to handle").isEmpty();
    }

    @Test
    default void aChildThatFailsIsStartedAgain() {
        aChildThatUndoesItself(1, "fails", true);
    }

    @Test
    default void aChildThatUndoesItselfFailsAStepWithoutRetries() {
        aChildThatUndoesItself(0, "END compensate", true);
    }

    @Test
    default void aChildThatUndoesItselfIsStartedAgain() {
        aChildThatUndoesItself(1, "END compensate", false);
    }

    /** The same with a child that is one per booking: the first gives its lock up when it has undone what it did. */
    @Test
    default void aChildThatUndoesItselfGivesItsLockUp() {
        aChildThatUndoesItself(1, "END compensate", true);
    }

    // ── a failed child picked up when its parent is not waiting for it any more ──

    private void aParentOfAFailedChild(String afterwards) {
        deployAParent(afterwards);
        worker().on("book", TestWorker.failThenSucceed(1));
        start("pays-and-books", "A");
        awaitIs("A", afterwards.equals("undone") ? ProcessStatus.COMPENSATED : ProcessStatus.ERROR);
    }

    private void deployAParent(String afterwards) {
        deploy("""
                id: books-a-hotel
                name: books a hotel
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: book, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: book}
                """);
        deploy("""
                id: pays-and-books
                name: pays and books
                version: 1
                %s
                steps:
                  - {id: start, type: START, name: s}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, %s preconditionStepId: start}
                  - {id: hotel, type: PROCESS, name: h, childWorkflowDefinitionId: books-a-hotel, retries: 0, %s preconditionStepId: pay}
                  - {id: end, type: END, name: e, preconditionStepId: hotel}
                %s""".formatted(afterwards.equals("locked") ? "processLock: { name: booking, key: bookingId }" : "",
                afterwards.equals("undone") ? "compensable: true, compensationStepId: refund," : "",
                afterwards.equals("undone") ? "compensable: true, compensationStepId: unbook," : "",
                afterwards.equals("undone") ? "  - {id: refund, type: ACTION, name: r, topic: w}\n  - {id: unbook, type: ACTION, name: u, topic: w}\n" : ""));
    }

    /** The parent had only failed: whichever of the two is retried, the hotel is booked once. */
    @Test
    default void theRetryOfTheParentBooksOnce() {
        aParentOfAFailedChild("failed");
        retry("A");
        awaitIs("A", ProcessStatus.COMPLETED);
        assertThat(worker().received().stream().filter(task -> task.stepId().equals("book"))).as("one failed, one booked").hasSize(2);
    }

    @Test
    default void theRetryOfTheChildAndThenOfItsParentBooksOnce() {
        aParentOfAFailedChild("failed");
        try {
            retryTheChild();
            await().atMost(SOON).until(() -> childOf("A").getStatus() == ProcessStatus.COMPLETED);
        } catch (RuntimeException refused) {
            // then nothing was booked
        }
        pause(1000);
        if (processOf("A").getStatus() == ProcessStatus.ERROR) {
            retry("A");
        }
        awaitIs("A", ProcessStatus.COMPLETED);
        assertThat(worker().received().stream().filter(task -> task.stepId().equals("book"))).as("one failed, one booked").hasSize(2);
    }

    /** The parent is rolled back for good: its child is not booked now, or what it books is undone. */
    @Test
    default void aFailedChildDoesNotBookForAParentThatWasRolledBack() {
        aParentOfAFailedChild("undone");
        try {
            retryTheChild();
        } catch (RuntimeException refused) {
            // as the parent's own retry is
        }
        pause(3000);
        var booked = childOf("A").getStatus() == ProcessStatus.COMPLETED;
        var unbooked = worker().received().stream().anyMatch(task -> task.stepId().equals("unbook"));
        assertThat(booked && !unbooked).as("booked, by the child of a trip that is " + processOf("A").getStatus()
                + ", and never undone").isFalse();
    }

    /** The parent goes on with what its child did, as if the child had not failed. */
    @Test
    default void theParentGoesOnWhenItsChildIsRetried() {
        aParentOfAFailedChild("failed");
        operations().retry(childOf("A").getId(), BOB);
        awaitIs("A", ProcessStatus.COMPLETED);
        booked(2);
    }

    @Test
    default void theParentGoesOnWhenTheStepOfItsChildIsRetried() {
        aParentOfAFailedChild("failed");
        operations().retryStep(childOf("A").getId(), stepOfChild("book").getId(), BOB);
        awaitIs("A", ProcessStatus.COMPLETED);
        booked(2);
    }

    @Test
    default void theParentGoesOnWhenItsChildRunsAgainFromAStep() {
        aParentOfAFailedChild("failed");
        operations().retryFromStep(childOf("A").getId(), "book", "again", BOB);
        awaitIs("A", ProcessStatus.COMPLETED);
        booked(2);
    }

    @Test
    default void theParentGoesOnWhenItsChildIsStartedOver() {
        aParentOfAFailedChild("failed");
        operations().restart(childOf("A").getId(), BOB);
        awaitIs("A", ProcessStatus.COMPLETED);
        booked(2);
    }

    @Test
    default void theParentGoesOnWhenTheStepOfItsChildIsCompletedByHand() {
        aParentOfAFailedChild("failed");
        operations().completeStep(childOf("A").getId(), stepOfChild("book").getId(), List.of(), "by phone", BOB);
        awaitIs("A", ProcessStatus.COMPLETED);
        booked(1);
    }

    /** A child that fails again fails its parent again. */
    @Test
    default void aChildThatFailsAgainFailsItsParentAgain() {
        aParentOfAFailedChild("failed");
        worker().on("book", TestWorker.fail());
        operations().retry(childOf("A").getId(), BOB);
        await().atMost(SOON).until(() -> bookings() == 2);
        awaitIs("A", ProcessStatus.ERROR);
        assertThat(childOf("A").getStatus()).isEqualTo(ProcessStatus.ERROR);
    }

    /** What an operator's batch, or «retry all» on an incident, does with both of them. */
    @Test
    default void theParentAndThenItsChildRetriedBookOnce() {
        bothRetried(true);
    }

    @Test
    default void theChildAndThenItsParentRetriedBookOnce() {
        bothRetried(false);
    }

    private void bothRetried(boolean parentFirst) {
        aParentOfAFailedChild("failed");
        var both = List.of(processOf("A").getId(), childOf("A").getId());
        for (var id : parentFirst ? both : both.reversed()) {
            try {
                operations().retry(id, BOB);
            } catch (ProcessOperationsService.ProcessStateConflictException refused) {
                // the other one does it
            }
        }
        awaitIs("A", ProcessStatus.COMPLETED);
        pause(500);
        booked(2);
    }

    @Test
    default void theChildOfAParentThatWasRolledBackIsNotRetriedAndSaysWhy() {
        aParentOfAFailedChild("undone");
        assertThatThrownBy(() -> operations().retry(childOf("A").getId(), BOB))
                .isInstanceOf(ProcessOperationsService.ProcessStateConflictException.class)
                .hasMessageContaining(processOf("A").getId());
    }

    /** It would work outside the lock its parent let go: the parent is the one to retry, and takes it first. */
    @Test
    default void theChildOfAParentThatGaveUpItsLockIsNotRetriedAndSaysWhatToDo() {
        aParentOfAFailedChild("locked");
        assertThatThrownBy(() -> operations().retry(childOf("A").getId(), BOB))
                .isInstanceOf(ProcessOperationsService.ProcessStateConflictException.class)
                .hasMessageContaining("retry the parent");
        operations().retry(processOf("A").getId(), BOB);
        awaitIs("A", ProcessStatus.COMPLETED);
        booked(2);
        nobodyHasALock();
    }

    @Test
    default void theChildOfACancelledParentIsNotRetriedAndSaysWhatToDo() {
        aParentOfAFailedChild("failed");
        cancel("A");
        assertThatThrownBy(() -> operations().retry(childOf("A").getId(), BOB))
                .isInstanceOf(ProcessOperationsService.ProcessStateConflictException.class)
                .hasMessageContaining("retry the parent");
    }

    @Test
    default void everyParentAboveGoesOnWhenTheLastChildIsRetried() {
        deploy("""
                id: agency
                name: sells a trip
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: trip, type: PROCESS, name: t, childWorkflowDefinitionId: pays-and-books, retries: 0, preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: trip}
                """);
        deployAParent("failed");
        worker().on("book", TestWorker.failThenSucceed(1));
        start("agency", "A");
        awaitIs("A", ProcessStatus.ERROR);
        var trip = childrenOf(stepOf("A", "trip").getId()).getFirst();
        var hotelStep = node().getBean(StepExecutionRepository.class).findByProcessId(trip.getId()).stream()
                .filter(step -> step.getStepId().equals("hotel")).findFirst().orElseThrow();
        operations().retry(childrenOf(hotelStep.getId()).getFirst().getId(), BOB);
        awaitIs("A", ProcessStatus.COMPLETED);
        booked(2);
    }

    private void booked(int times) {
        pause(500);
        assertThat(bookings()).as("asked to book").isEqualTo(times);
    }

    private long bookings() {
        return worker().received().stream().filter(task -> task.stepId().equals("book")).count();
    }

    private StepExecution stepOfChild(String stepId) {
        return node().getBean(StepExecutionRepository.class).findByProcessId(childOf("A").getId()).stream()
                .filter(step -> step.getStepId().equals(stepId)).findFirst().orElseThrow();
    }

    private List<Process> childrenOf(String stepExecutionId) {
        return ChildProcesses.of(node().getBean(ProcessRepository.class), stepExecutionId);
    }

    private void retryTheChild() {
        node().getBean(RetryProcessUseCase.class).handle(new RetryProcessCommand(childOf("A").getId()));
    }

    private io.mateu.workflow.domain.aggregates.Process childOf(String key) {
        return io.mateu.workflow.application.usecases.process.parentnotify.ChildProcesses.of(
                node().getBean(ProcessRepository.class), stepOf(key, "hotel").getId()).getFirst();
    }

    // ── a parent that has nothing to wait for ──

    /** The forEach goes on with the rest: the item that failed is booked again by itself, and the parent stays as it ended. */
    @Test
    default void theChildOfAnItemTheParentWentOnWithoutIsRetriedByItself() {
        deployBooks();
        deploy("""
                id: books-rooms
                name: books rooms, whichever fail
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: hotel, type: PROCESS, name: h, childWorkflowDefinitionId: books-a-hotel, retries: 0, forEach: { items: "['A', 'B']", as: item, onIterationFailure: continue }, preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: hotel}
                """);
        worker().on("book", TestWorker.failThenSucceed(1));
        start("books-rooms", "A");
        awaitIs("A", ProcessStatus.COMPLETED);
        var failed = node().getBean(StepExecutionRepository.class).findByProcessId(processOf("A").getId()).stream()
                .filter(StepExecution::isIteration).flatMap(item -> childrenOf(item.getId()).stream())
                .filter(child -> child.getStatus() == ProcessStatus.ERROR).toList();
        assertThat(failed).hasSize(1);
        operations().retry(failed.getFirst().getId(), BOB);
        await().atMost(SOON).until(() -> node().getBean(ProcessRepository.class).findById(failed.getFirst().getId())
                .orElseThrow().getStatus() == ProcessStatus.COMPLETED);
        booked(3);
        assertThat(processOf("A").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
    }

    /** The forEach was waiting to run the item again, and runs whole again: the child picked up meanwhile stops. */
    @Test
    default void theChildPickedUpWhileItsItemWaitedToBeRetriedStopsWhenTheForEachRunsAgain() {
        deployBooks();
        deploy("""
                id: books-again-later
                name: books, and again in an hour
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: hotel, type: PROCESS, name: h, childWorkflowDefinitionId: books-a-hotel, retryPolicy: { retries: 1, backoff: PT1H }, forEach: { items: "['A']", as: item }, preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: hotel}
                """);
        var asked = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        worker().on("book", (request, callback, n) -> asked.add(callback));
        start("books-again-later", "A");
        await().atMost(SOON).until(() -> asked.size() == 1);
        asked.getFirst().fail("full");
        var steps = node().getBean(StepExecutionRepository.class);
        var item = steps.findByProcessId(processOf("A").getId()).stream().filter(StepExecution::isIteration).findFirst().orElseThrow().getId();
        await().atMost(SOON).until(() -> steps.findById(item).orElseThrow().getStatus() == StepExecutionStatus.AWAITING_RETRY);
        operations().retry(childrenOf(item).getFirst().getId(), BOB);
        await().atMost(SOON).until(() -> asked.size() == 2);

        operations().retryFromStep(processOf("A").getId(), "hotel", "from the start", BOB);
        await().atMost(SOON).until(() -> asked.size() == 3);
        await().atMost(SOON).untilAsserted(() -> assertThat(childrenOf(item).getFirst().getStatus()).isEqualTo(ProcessStatus.CANCELLED));
        asked.get(2).complete();
        awaitIs("A", ProcessStatus.COMPLETED);
    }

    /** The first child hears late that something was done, and undoes it: the parent does not wait for that one. */
    @Test
    default void anEarlierChildStillUndoingDoesNotHoldUpTheNextOne() {
        deploy("""
                id: books-two-things
                name: books a room and a table at once
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: fork, type: FORK, name: f, preconditionStepId: start}
                  - {id: room, type: ACTION, name: r, topic: w, retries: 0, compensable: true, compensationStepId: giveBack, preconditionStepId: fork}
                  - {id: table, type: ACTION, name: t, topic: w, retries: 0, preconditionStepId: fork}
                  - {id: join, type: JOIN, name: j, preconditions: [{stepId: room}, {stepId: table}]}
                  - {id: end, type: END, name: e, preconditionStepId: join}
                  - {id: giveBack, type: ACTION, name: g, topic: w}
                """);
        deploy("""
                id: has-two-things-booked
                name: has them booked
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: hotel, type: PROCESS, name: h, childWorkflowDefinitionId: books-two-things, retries: 0, preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: hotel}
                """);
        var rooms = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        worker().on("room", (request, callback, n) -> rooms.add(callback));
        var tables = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        worker().on("table", (request, callback, n) -> tables.add(callback));
        var undoing = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        worker().on("giveBack", (request, callback, n) -> undoing.add(callback));
        start("has-two-things-booked", "A");
        for (int child = 0; child < 2; child++) {
            int many = child + 1;
            await().atMost(SOON).until(() -> rooms.size() == many && tables.size() == many);
            tables.get(child).fail("full");
            awaitIs("A", ProcessStatus.ERROR);
            if (child == 0) {
                operations().retry(processOf("A").getId(), BOB);
            }
        }
        rooms.getFirst().complete();
        await().atMost(SOON).until(() -> undoing.size() == 1);

        operations().retry(processOf("A").getId(), BOB);
        await().atMost(SOON).until(() -> rooms.size() == 3 && tables.size() == 3);
        undoing.getFirst().complete();
        rooms.get(2).complete();
        tables.get(2).complete();
        awaitIs("A", ProcessStatus.COMPLETED);
    }

    /** The group fails and goes on by its route: the child it had started stops, and what it had done is undone. */
    @Test
    default void theChildOfAGroupThatFailedStops() {
        deploy("""
                id: takes-and-books
                name: takes a room and confirms it
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: take, type: ACTION, name: t, topic: w, retries: 0, compensable: true, compensationStepId: giveBack, preconditionStepId: start}
                  - {id: confirm, type: ACTION, name: c, topic: w, retries: 0, preconditionStepId: take}
                  - {id: end, type: END, name: e, preconditionStepId: confirm}
                  - {id: giveBack, type: ACTION, name: g, topic: w}
                """);
        deploy("""
                id: group-with-a-child
                name: pays and books in a group
                version: 1
                groups:
                  - {id: both, name: b, onError: instead}
                steps:
                  - {id: start, type: START, name: s}
                  - {id: fork, type: FORK, name: f, group: both, preconditionStepId: start}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, group: both, preconditionStepId: fork}
                  - {id: hotel, type: PROCESS, name: h, childWorkflowDefinitionId: takes-and-books, retries: 0, group: both, preconditionStepId: fork}
                  - {id: join, type: JOIN, name: j, group: both, preconditions: [{stepId: pay}, {stepId: hotel}]}
                  - {id: instead, type: ACTION, name: i, topic: w, retries: 0}
                  - {id: xor, type: JOIN, name: x, joinType: XOR, preconditions: [{stepId: join}, {stepId: instead}]}
                  - {id: end, type: END, name: e, preconditionStepId: xor}
                """);
        var pay = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        worker().on("pay", (request, callback, n) -> pay.add(callback));
        var confirm = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        worker().on("confirm", (request, callback, n) -> confirm.add(callback));
        start("group-with-a-child", "A");
        await().atMost(SOON).until(() -> pay.size() == 1 && confirm.size() == 1);
        pay.getFirst().fail("no money");
        awaitIs("A", ProcessStatus.COMPLETED);
        await().atMost(SOON).untilAsserted(() -> assertThat(childOf("A").getStatus()).isEqualTo(ProcessStatus.COMPENSATED));
        assertThat(worker().received()).filteredOn(task -> task.stepId().equals("giveBack")).hasSize(1);
    }

    // ── a parent with another failure ──

    /** Retried now, the child would work for a parent that undoes it: the parent is the one to retry, or its other step. */
    @Test
    default void theChildOfAParentWithAnotherFailureIsNotRetriedOnlyToBeUndone() {
        aParentWithTwoFailures(true);
        assertThatThrownBy(() -> operations().retry(childOf("A").getId(), BOB))
                .isInstanceOf(ProcessOperationsService.ProcessStateConflictException.class)
                .hasMessageContaining("step pay").hasMessageContaining("retry the parent");
        assertThat(childOf("A").getStatus()).isEqualTo(ProcessStatus.ERROR);
        operations().retry(processOf("A").getId(), BOB);
        awaitIs("A", ProcessStatus.COMPLETED);
        booked(2);
        assertThat(worker().received()).noneMatch(task -> task.stepId().equals("unbook"));
    }

    /** Nothing would undo it: the child is retried, and the parent goes on when its other step is dealt with. */
    @Test
    default void theChildOfAParentWithAnotherFailureIsRetriedWhenNothingUndoesIt() {
        aParentWithTwoFailures(false);
        operations().retry(childOf("A").getId(), BOB);
        await().atMost(SOON).until(() -> stepOf("A", "hotel").getStatus() == io.mateu.workflow.domain.aggregates.StepExecutionStatus.COMPLETED);
        assertThat(processOf("A").getStatus()).isEqualTo(ProcessStatus.ERROR);
        operations().retry(processOf("A").getId(), BOB);
        awaitIs("A", ProcessStatus.COMPLETED);
        booked(2);
    }

    /** The console, and an application on the topic, get no answer: what was asked and not done is in the child's log. */
    @Test
    default void aRequestThatIsRefusedIsWrittenInTheLogOfTheChild() {
        deployBooks();
        deploy("""
                id: books-under-a-lock
                name: books under a lock
                version: 1
                processLock: { name: booking, key: bookingId }
                steps:
                  - {id: start, type: START, name: s}
                  - {id: hotel, type: PROCESS, name: h, childWorkflowDefinitionId: books-a-hotel, retries: 0, preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: hotel}
                """);
        worker().on("book", TestWorker.failThenSucceed(1));
        start("books-under-a-lock", "A");
        awaitIs("A", ProcessStatus.ERROR);
        var hotel = childOf("A").getId();
        var book = node().getBean(io.mateu.workflow.application.out.StepExecutionRepository.class).findByProcessId(hotel).stream()
                .filter(step -> step.getStepId().equals("book")).findFirst().orElseThrow().getId();
        await().atMost(SOON).until(() -> processOf("A").getFinished() != null);
        var asks = node().getBean(io.mateu.workflow.application.services.CommandDispatcher.class);
        asks.dispatch(new io.mateu.workflow.dtos.events.integration.RetryProcessRequested(hotel));
        asks.dispatch(new io.mateu.workflow.dtos.events.integration.RestartProcessRequested(hotel));
        asks.dispatch(new io.mateu.workflow.dtos.events.integration.RetryStepExecutionRequested(book, hotel));
        for (var operation : List.of("retry", "restart", "retry-step")) {
            refusedInTheLogOf(hotel, "[" + operation + "] by anonymous NOT carried out: ", 1);
        }
        // what the pages of the console ask before they ask for it
        assertThatThrownBy(() -> operations().refusePickUpNotApplied(hotel, null, "retry", BOB))
                .hasMessageContaining("gave up its lock when it failed: retry the parent");
        refusedInTheLogOf(hotel, "[retry] by " + BOB.subject() + " NOT carried out: ", 1);
        operations().refusePickUpNotApplied(processOf("A").getId(), null, "retry", BOB);
        assertThat(operations().asking(hotel, BOB)).as("nobody is judged").isNull();
        booked(1);
    }

    private void refusedInTheLogOf(String process, String start, int times) {
        await().atMost(SOON).untilAsserted(() -> assertThat(node().getBean(io.mateu.workflow.application.out.LogMessageRepository.class)
                .findByProcessId(process)).filteredOn(line -> String.valueOf(line.getMessage()).startsWith(start)
                        && line.getMessage().contains("gave up its lock when it failed: retry the parent")).hasSize(times));
    }

    private void deployBooks() {
        deploy("""
                id: books-a-hotel
                name: books a hotel
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: book, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: book}
                """);
    }

    private void aParentWithTwoFailures(boolean compensable) {
        deployBooks();
        deploy("""
                id: pays-while-it-books
                name: pays and books at once
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: fork, type: FORK, name: f, preconditionStepId: start}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, preconditionStepId: fork}
                  - {id: hotel, type: PROCESS, name: h, childWorkflowDefinitionId: books-a-hotel, retries: 0, %s preconditionStepId: fork}
                  - {id: join, type: JOIN, name: j, preconditions: [{stepId: pay}, {stepId: hotel}]}
                  - {id: end, type: END, name: e, preconditionStepId: join}
                %s""".formatted(compensable ? "compensable: true, compensationStepId: unbook," : "",
                compensable ? "  - {id: unbook, type: ACTION, name: r, topic: w}\n" : ""));
        var first = new java.util.concurrent.ConcurrentHashMap<String, TestWorker.WorkerCallback>();
        for (var step : List.of("pay", "book")) {
            worker().on(step, (request, callback, n) -> {
                if (first.putIfAbsent(step, callback) != null) {
                    callback.complete();
                }
            });
        }
        start("pays-while-it-books", "A");
        await().atMost(SOON).until(() -> first.size() == 2);
        first.get("pay").fail("no money");
        first.get("book").fail("no rooms");
        await().atMost(SOON).until(() -> List.of("pay", "hotel").stream().allMatch(step -> stepOf("A", step).getStatus()
                == io.mateu.workflow.domain.aggregates.StepExecutionStatus.ERROR));
        await().atMost(SOON).until(() -> childOf("A").getStatus() == ProcessStatus.ERROR);
        awaitIs("A", ProcessStatus.ERROR);
    }
}
