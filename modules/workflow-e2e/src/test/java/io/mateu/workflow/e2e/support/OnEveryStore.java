package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.security.AuthorizationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** What a scenario that runs on every kind of store needs to start processes, answer their tasks and look at them. */
public interface OnEveryStore {

    Duration SOON = Duration.ofSeconds(20);
    AuthorizationContext BOB = new AuthorizationContext("bob", List.of(), List.of());

    ConfigurableApplicationContext node();

    /** Events the store has set aside as impossible to handle. */
    default List<String> setAside() {
        return List.of();
    }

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

    default Map<String, TestWorker.WorkerCallback> answersByHand(Map<String, TestWorker.WorkerCallback> atWork, String... steps) {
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
            for (var lock : new ArrayList<>(List.of("ops/B-1", "hotel/B-1", "room/B-1", "booking/B-1"))) {
                var parts = lock.split("/");
                var outcome = locks.tryAcquire(parts[0], parts[1], "nobody");
                locks.releaseAll("nobody");
                assertThat(outcome).as(lock).isEqualTo(io.mateu.workflow.application.out.LockService.Outcome.ACQUIRED);
            }
        });
    }

    default void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
