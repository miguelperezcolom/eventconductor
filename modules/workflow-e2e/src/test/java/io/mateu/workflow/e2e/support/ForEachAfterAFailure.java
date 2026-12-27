package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A branch fails the process while the forEach of another branch is at work, which stops it. By whichever door the
 * process is picked up, the forEach does the iterations it had left before the JOIN lets anything through.
 */
public interface ForEachAfterAFailure {

    ConfigurableApplicationContext node();

    private RetryInsideALock on() {
        return this::node;
    }

    String TWO_BRANCHES = """
            id: rooms-and-payment
            name: a forEach on a branch and a payment on another
            version: 1
            steps:
              - {id: start, type: START, name: s}
              - {id: fork, type: FORK, name: f, preconditionStepId: start}
              - {id: room, type: ACTION, name: r, topic: w, retries: 0, preconditionStepId: fork, forEach: {items: rooms, mode: sequential}}
              - {id: pay, type: ACTION, name: p, topic: w, retries: 0, preconditionStepId: fork}
              - {id: join, type: JOIN, name: j, preconditionStepIds: [room, pay]}
              - {id: end, type: END, name: e, preconditionStepId: join}
            """;

    /** The first room is done and the second at its worker when the payment fails. */
    default List<String> stoppedAtTheSecondRoom(String yaml, String definition) {
        on().deploy(yaml);
        var pay = new CopyOnWriteArrayList<TestWorker.WorkerCallback>();
        on().worker().on("pay", (request, callback, n) -> {
            if (n == 1) pay.add(callback); else callback.complete();
        });
        var calls = new CopyOnWriteArrayList<String>();
        on().worker().on("room", (request, callback, n) -> {
            calls.add(request.taskExecutionId());
            if (n != 2) callback.complete();
        });
        MongoNodes.start(node(), definition, "A", new Variable("rooms", "[1,2,3]"), new Variable("bookingId", "B-1"));
        await().atMost(RetryInsideALock.SOON).until(() -> pay.size() == 1 && calls.size() == 2);
        pay.getFirst().fail();
        on().awaitIs("A", ProcessStatus.ERROR);
        await().atMost(RetryInsideALock.SOON).until(() -> room().getStatus() == StepExecutionStatus.CANCELLED);
        return calls;
    }

    private List<StepExecution> steps() {
        return node().getBean(StepExecutionRepository.class).findByProcessId(on().processOf("A").getId());
    }

    /** The step itself, not one of its iterations. */
    private StepExecution room() {
        return steps().stream().filter(s -> s.getStepId().equals("room") && !s.isIteration()).findFirst().orElseThrow();
    }

    private void theRestIsDone(Consumer<String> pickUp) {
        var calls = stoppedAtTheSecondRoom(TWO_BRANCHES, "rooms-and-payment");
        pickUp.accept("A");
        on().awaitIs("A", ProcessStatus.COMPLETED);
        for (var step : List.of("room", "pay", "join", "end")) {
            assertThat((step.equals("room") ? room() : on().stepOf("A", step)).getStatus()).as(step).isEqualTo(StepExecutionStatus.COMPLETED);
        }
        assertThat(calls).as("the room that was done is not done again").hasSize(4);
        assertThat(steps().stream().filter(s -> s.isIteration() && s.getStatus() == StepExecutionStatus.COMPLETED)
                .map(StepExecution::getItemIndex)).containsExactlyInAnyOrder(0, 1, 2);
    }

    @Test
    default void theProcessIsRetried() {
        theRestIsDone(on()::retry);
    }

    @Test
    default void theFailedStepIsRetried() {
        theRestIsDone(key -> node().getBean(io.mateu.workflow.application.services.CommandDispatcher.class).dispatch(
                new io.mateu.workflow.dtos.events.integration.RetryStepExecutionRequested(on().stepOf(key, "pay").getId(),
                        on().processOf(key).getId())));
    }

    @Test
    default void theProcessRunsAgainFromTheFailedStep() {
        theRestIsDone(key -> on().operations().retryFromStep(on().processOf(key).getId(), "pay", "again", RetryInsideALock.BOB));
    }

    @Test
    default void theFailedStepIsCompletedByHand() {
        theRestIsDone(key -> on().operations().completeStep(on().processOf(key).getId(), on().stepOf(key, "pay").getId(),
                List.of(), "paid by phone", RetryInsideALock.BOB));
    }

    /** The rooms are inside a section, whose lock another process has by now. */
    @Test
    default void insideASectionItWaitsForTheLock() {
        var calls = stoppedAtTheSecondRoom("""
                id: rooms-in-a-section
                name: a forEach inside a section and a payment on another branch
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: fork, type: FORK, name: f, preconditionStepId: start}
                  - {id: lock, type: LOCK, name: l, lockName: ops, lockKey: bookingId, preconditionStepId: fork}
                  - {id: room, type: ACTION, name: r, topic: w, retries: 0, preconditionStepId: lock, forEach: {items: rooms, mode: sequential}}
                  - {id: unlock, type: UNLOCK, name: u, lockName: ops, lockKey: bookingId, preconditionStepId: room}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, preconditionStepId: fork}
                  - {id: join, type: JOIN, name: j, preconditionStepIds: [unlock, pay]}
                  - {id: end, type: END, name: e, preconditionStepId: join}
                """, "rooms-in-a-section");
        on().deploy(RetryInsideALock.SECTION);
        var atWork = on().answersByHand("one");
        on().start("lock-retry", "B");
        on().awaitAtWork(atWork, "B", "one");
        on().retry("A");
        await().atMost(RetryInsideALock.SOON).until(() -> on().stepOf("A", "lock").getStatus() == StepExecutionStatus.WAITING_ON_LOCK
                && on().stepOf("A", "pay").getStatus() == StepExecutionStatus.COMPLETED);
        await().during(java.time.Duration.ofMillis(500)).atMost(RetryInsideALock.SOON).until(() -> calls.size() == 2);
        on().answer(atWork, "B", "one");
        on().awaitIs("A", ProcessStatus.COMPLETED);
        on().awaitIs("B", ProcessStatus.COMPLETED);
        assertThat(calls).hasSize(4);
        assertThat(on().stepOf("A", "join").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        on().nobodyHasALock();
    }

    /** Its group failed as well, and the flow took the group's route: that settled it, and no retry brings it back. */
    @Test
    default void theOneOfAGroupThatFailedStaysCancelled() {
        on().deploy("""
                id: rooms-in-a-group
                name: a forEach in a group that fails after the payment does
                version: 1
                groups:
                  - {id: g, name: G, onError: apologise}
                steps:
                  - {id: start, type: START, name: s}
                  - {id: fork, type: FORK, name: f, preconditionStepId: start}
                  - {id: room, type: ACTION, name: r, topic: w, retries: 0, preconditionStepId: fork, group: g, forEach: {items: rooms, mode: sequential}}
                  - {id: hotel, type: ACTION, name: h, topic: w, retries: 0, preconditionStepId: fork, group: g}
                  - {id: apologise, type: ACTION, name: a, topic: w, retries: 0}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, preconditionStepId: fork}
                  - {id: end, type: END, name: e, preconditionStepIds: [apologise, pay]}
                """);
        Map<String, TestWorker.WorkerCallback> first = new ConcurrentHashMap<>();
        for (var step : List.of("room", "hotel", "pay")) {
            on().worker().on(step, (request, callback, n) -> {
                if (first.putIfAbsent(step, callback) != null) callback.complete();
            });
        }
        MongoNodes.start(node(), "rooms-in-a-group", "A", new Variable("rooms", "[1,2,3]"));
        await().atMost(RetryInsideALock.SOON).until(() -> first.size() == 3);
        first.get("pay").fail();
        await().atMost(RetryInsideALock.SOON).until(() -> room().getStatus() == StepExecutionStatus.CANCELLED);
        first.get("hotel").fail();
        await().atMost(RetryInsideALock.SOON).until(() -> on().stepOf("A", "hotel").getStatus() == StepExecutionStatus.ERROR);
        on().retry("A");
        on().awaitIs("A", ProcessStatus.COMPLETED);
        assertThat(on().stepOf("A", "apologise").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(room().getStatus()).isEqualTo(StepExecutionStatus.CANCELLED);
        assertThat(on().worker().invocationsOf("room")).isEqualTo(1);
    }

    /** What else can be under way on another branch keeps going, or its place, and is done when the process ends. */
    @Test
    default void theOtherKindsOfStepGoOnToo() {
        on().deploy(RetryInsideALock.SECTION);
        on().deploy("""
                id: rooms-child
                name: child
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: inside, type: ACTION, name: i, topic: w, preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: inside}
                """);
        on().deploy("""
                id: many-branches
                name: one of each
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: fork, type: FORK, name: f, preconditionStepId: start}
                  - {id: pay, type: ACTION, name: p, topic: w, retries: 0, preconditionStepId: fork}
                  - {id: lock, type: LOCK, name: l, lockName: ops, lockKey: bookingId, preconditionStepId: fork}
                  - {id: child, type: PROCESS, name: c, childWorkflowDefinitionId: rooms-child, preconditionStepId: fork}
                  - {id: pause, type: TIMER, name: t, duration: PT2S, preconditionStepId: fork}
                  - {id: wait, type: WAIT_FOR_MESSAGE, name: w, messageName: rooms-paid, correlationExpression: businessKey, preconditionStepId: fork}
                  - {id: again, type: ACTION, name: g, topic: w, retries: 3, preconditionStepId: fork}
                  - {id: atwork, type: ACTION, name: k, topic: w, retries: 0, preconditionStepId: fork}
                  - {id: join, type: JOIN, name: j, preconditionStepIds: [pay, lock, child, pause, wait, again, atwork]}
                  - {id: end, type: END, name: e, preconditionStepId: join}
                """);
        var holder = on().answersByHand("one");
        on().start("lock-retry", "B");
        on().awaitAtWork(holder, "B", "one");
        Map<String, TestWorker.WorkerCallback> atWork = new ConcurrentHashMap<>();
        for (var step : List.of("inside", "atwork")) {
            on().worker().on(step, (request, callback, n) -> atWork.put(step, callback));
        }
        on().worker().on("again", TestWorker.failThenSucceed(1));
        on().worker().on("pay", TestWorker.failThenSucceed(1));
        on().start("many-branches", "A");
        on().awaitIs("A", ProcessStatus.ERROR);
        await().atMost(RetryInsideALock.SOON).until(() -> atWork.size() == 2);
        on().retry("A");
        await().atMost(RetryInsideALock.SOON).until(() -> on().stepOf("A", "pay").getStatus() == StepExecutionStatus.COMPLETED);
        atWork.values().forEach(TestWorker.WorkerCallback::complete);
        on().answer(holder, "B", "one");
        node().getBean(io.mateu.workflow.application.services.CommandDispatcher.class).dispatch(
                new io.mateu.workflow.dtos.events.integration.MessageReceived("rooms-paid", "A", List.of()));
        on().awaitIs("A", ProcessStatus.COMPLETED);
        assertThat(steps()).allSatisfy(step -> assertThat(step.getStatus()).as(step.getStepId()).isEqualTo(StepExecutionStatus.COMPLETED));
    }
}
