package io.mateu.workflowdist;

import io.mateu.workflow.application.usecases.directoryimport.ImportWorkflowDefinitionsFromDirectoryUseCase;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflowdist.support.AbstractDistTest;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.MariaDbPods;
import io.mateu.workflowdist.support.WorkerStub;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kafka mode on a MariaDB left in its default isolation, REPEATABLE READ. It is not what the documentation asks for, and
 * it costs repeated work, but no process stops for good: neither over the rows the server refuses because they changed
 * since the transaction began (error 1020), nor over what that transaction did not see.
 */
class MariaDbRepeatableReadTest extends AbstractDistTest {

    @BeforeAll
    static void infra() {
        DistInfra.ensureWorkerStarted();
    }

    private static void importDefinitions(ConfigurableApplicationContext pod) throws Exception {
        var dir = Files.createTempDirectory("maria");
        for (var name : List.of("dist-booking-lock.json", "dist-early-payment.json")) {
            try (var in = MariaDbRepeatableReadTest.class.getResourceAsStream("/workflows/" + name)) {
                Files.copy(in, dir.resolve(name));
            }
        }
        assertThat(pod.getBean(ImportWorkflowDefinitionsFromDirectoryUseCase.class).handle(List.of(dir.toString())).errors()).isEmpty();
    }

    private static void allComplete(JdbcTemplate jdbc, String run, int processes) throws Exception {
        var deadline = System.currentTimeMillis() + 120_000L;
        int done = 0;
        while (done < processes && System.currentTimeMillis() < deadline) {
            Thread.sleep(500);
            done = jdbc.queryForObject("SELECT count(*) FROM process_entity WHERE status = 'COMPLETED' AND business_key LIKE ?", Integer.class, run + "%");
        }
        if (done < processes) {
            Thread.sleep(20_000); // nothing moving any more?
            int later = jdbc.queryForObject("SELECT count(*) FROM process_entity WHERE status = 'COMPLETED' AND business_key LIKE ?", Integer.class, run + "%");
            done = later;
        }
        assertThat(done).as("completed; stuck: %s; locks: %s; queue: %s; kept messages: %s; outbox: %s",
                jdbc.queryForList("SELECT s.step_id, s.status, count(*) n FROM step_execution_entity s JOIN process_entity p ON p.id = s.process_id"
                        + " WHERE p.status <> 'COMPLETED' AND s.status NOT IN ('COMPLETED','CREATED') AND p.business_key LIKE ? GROUP BY s.step_id, s.status", run + "%"),
                jdbc.queryForList("SELECT lock_key, holder_process_id FROM process_lock"),
                jdbc.queryForList("SELECT lock_key, count(*) n FROM process_lock_waiter GROUP BY lock_key"),
                jdbc.queryForObject("SELECT count(*) FROM buffered_message", Integer.class),
                jdbc.queryForList("SELECT status, count(*) n FROM outbox_message_entity WHERE status <> 'Sent' GROUP BY status"))
                .isEqualTo(processes);
    }

    @Test
    void everyProcessGetsItsLock() throws Exception {
        var database = MariaDbPods.newDatabase();
        try (var a = DistInfra.startOrchestrator(MariaDbPods.pod(database, false));
             var b = DistInfra.startOrchestrator(MariaDbPods.pod(database, false))) {
            importDefinitions(a);
            Thread.sleep(6000); // both in the consumer groups
            var run = "lock-" + UUID.randomUUID().toString().substring(0, 6) + "-";
            for (int i = 0; i < 400; i++) {
                DistInfra.publishUpstreamAsync(new ProcessCreationRequested("dist-booking-lock", run + i,
                        List.of(new Variable("bookingId", run + (i % 8)))));
                Thread.sleep(15); // they keep coming while others let go of the same key
            }
            DistInfra.flushProducer();
            allComplete(MariaDbPods.jdbc(database), run, 400);
        }
    }

    /** The insert of the kept message takes 2 s (a trigger: a slow disk, a busy server); the wait starts 700 ms after it is sent. */
    @Test
    void aStepThatStartsWaitingWhileItsMessageIsKeptGetsIt() throws Exception {
        var database = MariaDbPods.newDatabase();
        var jdbc = MariaDbPods.jdbc(database);
        try (var pod = DistInfra.startOrchestrator(MariaDbPods.pod(database, false))) {
            importDefinitions(pod);
            jdbc.execute("CREATE TRIGGER slow_keep BEFORE INSERT ON buffered_message FOR EACH ROW SET @slept = SLEEP(2)");
            Thread.sleep(6000);
            var run = "paid-" + UUID.randomUUID().toString().substring(0, 6) + "-";
            WorkerStub.on("dist-early-payment", "check", (task, n) -> {
                var key = task.variables().stream().filter(v -> v.name().equals("k")).findFirst().orElseThrow().value();
                // On a partition of its own: behind the message, on the same one, the worker's answer would wait for it.
                DistInfra.publishUpstreamOn(key.charAt(key.length() - 1) - '0', new MessageReceived("early-payment", key, List.of()));
                try {
                    Thread.sleep(700);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                WorkerStub.complete(task);
            });
            for (int i = 0; i < 5; i++) {
                DistInfra.publishUpstreamAsync(new ProcessCreationRequested("dist-early-payment", run + i, List.of(new Variable("k", run + i))));
                DistInfra.flushProducer();
                Thread.sleep(4000);
            }
            allComplete(jdbc, run, 5);
        }
    }
}
