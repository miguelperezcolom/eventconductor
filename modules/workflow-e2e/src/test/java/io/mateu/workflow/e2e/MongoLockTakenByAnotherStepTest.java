package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.usecases.lock.ExpireLockLeasesUseCase;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.Definitions;
import io.mateu.workflow.e2e.support.MongoNodes;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Two steps of a process queue for one lock, and the one that queued first is cancelled before its turn: the lock goes to
 * the other. MongoDB remembers who it was granted to until it is woken; asked again by the next pass, it took the lock
 * away from the step that was inside.
 */
class MongoLockTakenByAnotherStepTest {

    final List<ConfigurableApplicationContext> nodes = new ArrayList<>();
    final String database = MongoNodes.freshDatabase();

    private ConfigurableApplicationContext node(String name, String... extra) {
        var node = MongoNodes.node(name, database, null, extra);
        nodes.add(node);
        return node;
    }

    @AfterEach
    void down() {
        MongoNodes.mend();
        nodes.forEach(ConfigurableApplicationContext::close);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void theLockIsKept(boolean aCancelledStepWasFirst) {
        var node = node("a");
        Definitions.deploy(node.getBean(WorkflowDefinitionRepository.class), """
                id: two-branches-queue
                name: two branches queue for the hotel and the first one's group fails
                version: 1
                groups:
                  - {id: g, name: G, onError: ask}
                steps:
                  - {id: start, type: START, name: s}
                  - {id: fork, type: FORK, name: f, preconditionStepId: start}
                  - {id: lock-a, type: LOCK, name: la, lockName: hotel, lockKey: hotel, preconditionStepId: fork, group: g}
                  - {id: check, type: ACTION, name: c, topic: c, retries: 0, preconditionStepId: fork, group: g}
                  - {id: join-a, type: JOIN, name: ja, preconditionStepIds: [lock-a, check], group: g}
                  - {id: ask, type: ACTION, name: ask, topic: p}
                  - {id: lock-b, type: LOCK, name: lb, lockName: hotel, lockKey: hotel, preconditionStepId: fork}
                  - {id: work-b, type: ACTION, name: wb, topic: b, preconditionStepId: lock-b}
                  - {id: end, type: END, name: e, preconditionStepId: work-b}
                """);
        Definitions.deploy(node.getBean(WorkflowDefinitionRepository.class), """
                id: one-at-a-time
                name: one at a time in the hotel
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: lock, type: LOCK, name: l, lockName: hotel, lockKey: hotel, preconditionStepId: start}
                  - {id: hold, type: ACTION, name: h, topic: h, preconditionStepId: lock}
                  - {id: end, type: END, name: e, preconditionStepId: hold}
                """);
        var release = new AtomicReference<TestWorker.WorkerCallback>();
        var worker = MongoNodes.worker(node);
        worker.on("hold", (request, callback, n) -> release.compareAndSet(null, callback));
        MongoNodes.start(node, "one-at-a-time", "first", new Variable("hotel", "H"));
        worker.on("check", aCancelledStepWasFirst ? TestWorker.fail() : TestWorker.deferForever());
        worker.on("ask", TestWorker.deferForever());
        worker.on("work-b", TestWorker.deferForever());
        MongoNodes.start(node, "two-branches-queue", "second", new Variable("hotel", "H"));
        assertThat(MongoNodes.step(node, "second", "lock-a").getStatus())
                .isEqualTo(aCancelledStepWasFirst ? StepExecutionStatus.CANCELLED : StepExecutionStatus.WAITING_ON_LOCK);
        assertThat(MongoNodes.step(node, "second", "lock-b").getStatus()).isEqualTo(StepExecutionStatus.WAITING_ON_LOCK);
        release.get().complete();
        await().atMost(Duration.ofSeconds(10)).until(() -> MongoNodes.step(node, "second", "work-b").getStatus() == StepExecutionStatus.PENDING);
        MongoNodes.start(node, "one-at-a-time", "third", new Variable("hotel", "H"));
        assertThat(MongoNodes.step(node, "third", "lock").getStatus()).isEqualTo(StepExecutionStatus.WAITING_ON_LOCK);

        node.getBean(ExpireLockLeasesUseCase.class).handle(); // what runs by itself every minute
        sleep(1000);
        assertThat(MongoNodes.step(node, "second", "work-b").getStatus()).isEqualTo(StepExecutionStatus.PENDING);
        assertThat(MongoNodes.step(node, "third", "lock").getStatus()).as("the third process's LOCK while the second is still inside")
                .isEqualTo(StepExecutionStatus.WAITING_ON_LOCK);

        // Told once more, as when the node died before it could note that it had: it is inside, and stays there.
        node.getBean(io.mateu.workflow.application.usecases.process.stepover.StepOverProcessUseCase.class).wake(
                new io.mateu.workflow.application.out.LockService.Grant("hotel", "H", MongoNodes.process(node, "second").getId(),
                        MongoNodes.step(node, "second", "lock-a").getId()), "acquired");
        assertThat(MongoNodes.step(node, "third", "lock").getStatus()).isEqualTo(StepExecutionStatus.WAITING_ON_LOCK);
    }

    @Test
    void theFirstStepTakesIt() {
        theLockIsKept(false);
    }

    @Test
    void anotherStepTakesItWhenTheFirstIsGone() {
        theLockIsKept(true);
    }
}
