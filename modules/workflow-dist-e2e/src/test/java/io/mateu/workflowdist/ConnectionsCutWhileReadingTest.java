package io.mateu.workflowdist;

import io.mateu.workflowdist.support.AbstractDistTest;
import io.mateu.workflowdist.support.DistInfra;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.sql.DriverManager;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The database cuts the engine's connections again and again while it works, as when it is killed. An event being
 * handled at that moment is handled again: a lookup over a cut connection says there is nothing, and the event was
 * parked for naming a step that does not exist.
 */
class ConnectionsCutWhileReadingTest extends AbstractDistTest {

    static final int PROCESSES = 150;

    static ConfigurableApplicationContext orchestrator;

    @BeforeAll
    static void startPod() {
        DistInfra.ensureWorkerStarted();
        orchestrator = DistInfra.startOrchestrator(Map.of());
    }

    @AfterAll
    static void stopPod() {
        if (orchestrator != null) {
            orchestrator.close();
        }
    }

    @Test
    void everyProcessEndsAfterItsConnectionsWereCut() throws Exception {
        for (int i = 0; i < PROCESSES; i++) {
            createProcess("dist-sequential-3", "cut-" + i);
        }
        try (var con = DriverManager.getConnection(DistInfra.jdbcUrlFor("postgres"), DistInfra.postgresUsername(), DistInfra.postgresPassword());
             var cut = con.prepareStatement("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                     + " WHERE pid <> pg_backend_pid() AND datname IS NOT NULL AND state <> 'idle'")) {
            for (int i = 0; i < 100; i++) {
                cut.execute();
                Thread.sleep(50);
            }
        }
        await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
            for (int i = 0; i < PROCESSES; i++) {
                assertThat(processStatus("cut-" + i)).as("cut-" + i).contains("COMPLETED");
            }
        });
    }
}
