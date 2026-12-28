package io.mateu.workflow.e2e.support;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * An operator steps in half way, while a group undoes its work or between two sections, and the process gets to its end:
 * each thing is undone once, and nobody waits for a lock with another in its hands.
 */
public interface AnOperatorStepsInHalfWay extends OnEveryStore {

    // ── a retry from a step that waits for one lock with another in its hands ──

    /** One process at a time for the desk and for the hotel; the desk is let go first when {@code chained}. */
    private void retriedFromTheFirstLock(boolean chained) {
        deploy("""
                id: desk-then-hotel
                name: the desk and then the hotel
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: desk, type: LOCK, name: d, lockName: ops, lockKey: bookingId, preconditionStepId: start}
                  - {id: hotel, type: LOCK, name: h, lockName: hotel, lockKey: bookingId, preconditionStepId: desk}
                  - {id: ask, type: ACTION, name: a, topic: w, retries: 0, preconditionStepId: hotel}
                  - {id: first, type: UNLOCK, name: f, lockName: %s, lockKey: bookingId, preconditionStepId: ask}
                  - {id: book, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: first}
                  - {id: second, type: UNLOCK, name: g, lockName: %s, lockKey: bookingId, preconditionStepId: book}
                  - {id: end, type: END, name: e, preconditionStepId: second}
                """.formatted(chained ? "ops" : "hotel", chained ? "hotel" : "ops"));
        var atWork = answersByHand("book");
        start("desk-then-hotel", "A");
        awaitAtWork(atWork, "A", "book");
        start("desk-then-hotel", "B");
        await().atMost(SOON).until(() -> stepOf("B", chained ? "hotel" : "desk").getStatus() == StepExecutionStatus.WAITING_ON_LOCK);
        atWork.clear();
        operations().retryFromStep(processOf("A").getId(), "desk", "again", BOB);
        // whichever goes first, both get to the end
        await().atMost(SOON).untilAsserted(() -> {
            atWork.values().removeIf(callback -> {
                callback.complete();
                return true;
            });
            assertThat(List.of(processOf("A").getStatus(), processOf("B").getStatus()))
                    .as(() -> "A waits at " + stepOf("A", "desk").getStatus() + ", B at " + stepOf("B", "hotel").getStatus())
                    .containsOnly(ProcessStatus.COMPLETED);
        });
        nobodyHasALock();
    }

    @Test
    default void theRetryFromTheOuterLockGoesOn() {
        retriedFromTheFirstLock(false);
    }

    @Test
    default void theRetryFromTheFirstOfTwoChainedLocksGoesOn() {
        retriedFromTheFirstLock(true);
    }

    // ── a group whose undoing is cancelled half way, and the process retried ──

    private void aGroupIsUndoneOnce(boolean cancelledHalfWay) {
        deploy("""
                id: rooms-and-a-car
                name: two rooms and a car, or a call
                version: 1
                groups:
                  - {id: trip, onError: call}
                steps:
                  - {id: start, type: START, name: s}
                  - {id: room, type: ACTION, name: r, topic: w, retries: 0, group: trip, forEach: { items: "['A', 'B']", as: item }, compensable: true, compensationStepId: free, preconditionStepId: start}
                  - {id: car, type: ACTION, name: c, topic: w, retries: 0, group: trip, preconditionStepId: room}
                  - {id: call, type: ACTION, name: k, topic: w}
                  - {id: join, type: JOIN, name: j, joinType: XOR, preconditions: [{stepId: car}, {stepId: call}]}
                  - {id: end, type: END, name: e, preconditionStepId: join}
                  - {id: free, type: ACTION, name: f, topic: w}
                """);
        worker().on("car", TestWorker.fail());
        var freed = new CopyOnWriteArrayList<String>();
        var held = new CopyOnWriteArrayList<Runnable>();
        worker().on("free", (request, callback, n) -> {
            var item = request.variables().stream().filter(v -> v.name().equals("item")).findFirst().orElseThrow().value();
            Runnable free = () -> {
                freed.add(String.valueOf(item));
                callback.complete();
            };
            if (cancelledHalfWay && n == 2) {
                held.add(free);
            } else {
                free.run();
            }
        });
        start("rooms-and-a-car", "A");
        if (cancelledHalfWay) {
            await().atMost(SOON).until(() -> held.size() == 1 && freed.size() == 1);
            cancel("A"); // the second room is not freed: its worker drops the task
            retry("A");
        }
        awaitIs("A", ProcessStatus.COMPLETED);
        pause(1000);
        assertThat(freed).as("the rooms given back, in a process that is COMPLETED").containsExactlyInAnyOrder("A", "B");
    }

    @Test
    default void eachRoomOfAFailedGroupIsFreedOnce() {
        aGroupIsUndoneOnce(false);
    }

    @Test
    default void eachRoomIsFreedOnceWhenItWasCancelledHalfWayAndRetried() {
        aGroupIsUndoneOnce(true);
    }

    // ── a group that was undone, and the process cancelled on its route ──

    /** Two rooms that are given back by one step, or by hand when that fails; then a car, or a call. */
    private void cancelledOnTheRouteOfTheGroup(TestWorker.Behavior free) {
        deploy("""
                id: rooms-and-a-car
                name: two rooms and a car, or a call
                version: 1
                groups:
                  - {id: trip, onError: call}
                steps:
                  - {id: start, type: START, name: s}
                  - {id: one, type: ACTION, name: r, topic: w, retries: 0, group: trip, compensable: true, compensationStepId: free, preconditionStepId: start}
                  - {id: two, type: ACTION, name: t, topic: w, retries: 0, group: trip, compensable: true, compensationStepId: free, preconditionStepId: one}
                  - {id: car, type: ACTION, name: c, topic: w, retries: 0, group: trip, preconditionStepId: two}
                  - {id: call, type: ACTION, name: k, topic: w, retries: 0}
                  - {id: join, type: JOIN, name: j, joinType: XOR, preconditions: [{stepId: car}, {stepId: call}]}
                  - {id: end, type: END, name: e, preconditionStepId: join}
                  - {id: free, type: ACTION, name: f, topic: w, retries: 0, onErrorStepId: byHand}
                  - {id: byHand, type: ACTION, name: h, topic: w}
                """);
        worker().on("car", TestWorker.fail());
        worker().on("free", free);
        worker().on("call", TestWorker.deferForever());
        start("rooms-and-a-car", "A");
        await().atMost(SOON).until(() -> worker().invocationsOf("call") == 1);
        cancel("A");
        worker().on("call", TestWorker.succeed());
    }

    /** What the first run undid is not what the second one did. */
    @Test
    default void whatTheProcessDoesAgainIsUndoneAgain() {
        cancelledOnTheRouteOfTheGroup(TestWorker.succeed());
        assertThat(worker().invocationsOf("free")).isEqualTo(2);
        operations().restart(processOf("A").getId(), BOB);
        awaitIs("A", ProcessStatus.COMPLETED);
        assertThat(worker().invocationsOf("free")).as("rooms given back, two in each run").isEqualTo(4);
    }

    @Test
    default void whatTheFallbackUndidIsNotUndoneAgain() {
        cancelledOnTheRouteOfTheGroup(TestWorker.fail());
        var before = worker().invocationsOf("free");
        assertThat(worker().invocationsOf("byHand")).isEqualTo(before).isPositive();
        retry("A");
        awaitIs("A", ProcessStatus.COMPLETED);
        assertThat(worker().invocationsOf("free")).as("times a room was given back").isEqualTo(before);
        assertThat(worker().invocationsOf("byHand")).isEqualTo(before);
    }
}
