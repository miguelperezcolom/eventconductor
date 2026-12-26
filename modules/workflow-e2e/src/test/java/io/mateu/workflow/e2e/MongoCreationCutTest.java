package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.sync.SyncInvocationService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.MongoNodes;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * On MongoDB a start runs the process's first steps before it returns. One connection cut then, and what the start had
 * recorded of itself (the idempotency key, the singleton's last start) is taken back, though the process is there.
 */
class MongoCreationCutTest {

    static final AuthorizationContext ANN = new AuthorizationContext("ann", List.of(), List.of());
    String database;
    ConfigurableApplicationContext node;

    @BeforeEach
    void up() {
        database = MongoNodes.freshDatabase();
        node = MongoNodes.node("alive", database, null, "--workflow.mongo.outbox.inline-grace-ms=1000",
                "--workflow.mongo.outbox.claim-lease-ms=1000");
    }

    @AfterEach
    void down() {
        MongoNodes.mend();
        node.close();
    }

    private void sameRequestTwice(String cutCollection, int cuts) {
        // The cut finds the worker answering its first task: a step of a process that exists.
        MongoNodes.worker(node).on("book", (request, callback, invocation) -> {
            if (invocation == 1 && cutCollection.equals("ec_step_execution")) {
                MongoNodes.cut("alive", database, cutCollection, 1, "update");
            }
            callback.complete(List.of(TestWorker.var("bookingId", "B-" + request.processId()), TestWorker.var("confirmation", "ok")));
        });
        var service = node.getBean(SyncInvocationService.class);
        var request = new SyncInvocationService.StartRequest("sync-reply-end", "key-1", null, Map.of("guest", "Ann"),
                Duration.ZERO, ANN);
        if (cutCollection.equals("ec_process")) {
            MongoNodes.cut("alive", database, cutCollection, 1, "update");
        }
        String first = null;
        try {
            first = service.start(request).invocation().processId();
        } catch (RuntimeException theCut) {
            assertThat(cuts).isEqualTo(1);
        }
        assertThat(MongoNodes.mend()).as("cuts").isEqualTo(cuts);
        var second = service.start(request).invocation().processId(); // the client's retry, same Idempotency-Key
        if (first != null) {
            assertThat(second).isEqualTo(first);
        }
        var processes = node.getBean(ProcessRepository.class);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(processes.findAll())
                .allMatch(p -> p.getStatus() == ProcessStatus.COMPLETED));
        assertThat(processes.findAll()).as("processes booked for one Idempotency-Key").hasSize(1);
    }

    @Test
    void controlTheSameRequestTwiceBooksOnce() {
        sameRequestTwice("none", 0);
    }

    @Test
    void controlACutBeforeTheProcessIsStored() {
        sameRequestTwice("ec_process", 1);
    }

    @Test
    void aCutAfterTheProcessIsStoredStillBooksOnce() {
        sameRequestTwice("ec_step_execution", 1);
    }

    private void singletonAfterItsFirstStart(boolean cut) {
        MongoNodes.worker(node).on("api-reconcile", (request, callback, invocation) -> {
            if (cut && invocation == 1) {
                MongoNodes.cut("alive", database, "ec_step_execution", 1, "update");
                // the worker says it has started, and the engine cannot write it down
                node.getBean(io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase.class).handle(
                        new io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand(request.taskExecutionId(),
                                List.of(), "", io.mateu.workflow.domain.aggregates.StepExecutionStatus.RUNNING));
            }
            // and the work goes on somewhere else: no answer yet
        });
        var operations = node.getBean(ProcessOperationsService.class);
        try {
            operations.start("api-singleton", null, List.of(new Variable("account", "A-1")), ANN, null);
        } catch (RuntimeException theCut) {
            assertThat(cut).isTrue();
        }
        assertThat(MongoNodes.mend()).as("cuts").isEqualTo(cut ? 1 : 0);
        var processes = node.getBean(ProcessRepository.class);
        assertThat(processes.findAll()).hasSize(1);
        assertThat(processes.findAll().getFirst().getStatus()).isEqualTo(ProcessStatus.RUNNING);
        operations.start("api-singleton", null, List.of(new Variable("account", "A-1")), ANN, null);
        assertThat(processes.findAll()).as("running at once for a singleton: skip").hasSize(1);
    }

    @Test
    void controlASecondStartOfASingletonIsSkipped() {
        singletonAfterItsFirstStart(false);
    }

    @Test
    void aSecondStartOfASingletonIsSkippedThoughTheFirstWasCutShort() {
        singletonAfterItsFirstStart(true);
    }
}
