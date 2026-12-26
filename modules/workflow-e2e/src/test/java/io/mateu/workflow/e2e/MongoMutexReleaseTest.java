package io.mateu.workflow.e2e;

import io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.MongoNodes;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** One connection cut in the delete that gives a lease back: the node is alive, and must go on with what it held. */
class MongoMutexReleaseTest {

    static String database;
    static ConfigurableApplicationContext node;

    @BeforeAll
    static void up() {
        database = MongoNodes.freshDatabase();
        node = MongoNodes.node("alive", database, null);
        MongoNodes.worker(node).on("s1", TestWorker.deferForever());
        MongoNodes.worker(node).on("work", TestWorker.deferForever());
    }

    @AfterAll
    static void down() {
        MongoNodes.mend();
        node.close();
    }

    private void cancelAfterACut(String key, String collection) {
        MongoNodes.start(node, "sequential-3", key);
        var id = MongoNodes.process(node, key).id();
        MongoNodes.cut("alive", database, collection, 1, "delete");
        try {
            node.getBean(io.mateu.workflow.application.usecases.process.pause.PauseProcessUseCase.class)
                    .handle(new io.mateu.workflow.application.usecases.process.pause.PauseProcessCommand(id));
        } catch (RuntimeException theCut) {
            // the caller is told; what matters is what comes next
        }
        assertThat(MongoNodes.mend()).as("cuts").isEqualTo(collection.equals("ec_process_lock") ? 1 : 0);
        // The database is back. Waits 10 s for the lock (workflow.process-lock-timeout-seconds).
        assertThatCode(() -> node.getBean(CancelProcessUseCase.class).handle(new CancelProcessCommand(id)))
                .doesNotThrowAnyException();
        assertThat(MongoNodes.process(node, key).getStatus()).isEqualTo(ProcessStatus.CANCELLED);
    }

    @Test
    void controlWithoutTheCut() {
        cancelAfterACut("mutex-0", "ec_nothing");
    }

    @Test
    void theNodeGoesOnWithTheProcessWhoseLeaseItCouldNotGiveBack() {
        cancelAfterACut("mutex-1", "ec_process_lock");
    }

    /** Every scheduled job gives its lease back in one collection, several times a second: some of the cuts are the cron's. */
    @Test
    void cronGoesOnThoughItsLeaseCouldNotBeGivenBack() throws Exception {
        var db = MongoNodes.freshDatabase();
        try (var scheduler = MongoNodes.node("cron", db, null, "--workflow.cron-enabled=true", "--workflow.cron-scan-interval-ms=200")) {
            var processes = scheduler.getBean(io.mateu.workflow.application.out.ProcessRepository.class);
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(() -> !processes.findAll().isEmpty());
            MongoNodes.cut("cron", db, "ec_scheduler_lock", 40, "delete");
            Thread.sleep(6_000);
            assertThat(MongoNodes.mend()).as("cuts").isGreaterThan(5);
            var before = processes.findAll().size();
            Thread.sleep(8_000);
            assertThat(processes.findAll().size() - before).as("starts of the every-second schedules in 8 s").isGreaterThanOrEqualTo(6);
        }
    }
}
