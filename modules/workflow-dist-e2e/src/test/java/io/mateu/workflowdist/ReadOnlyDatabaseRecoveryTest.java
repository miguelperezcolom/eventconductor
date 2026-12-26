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
 * The database refuses writes for a few seconds and then takes them again: what a managed PostgreSQL does when its
 * disk is nearly full (default_transaction_read_only), or a switchover while the old primary still answers. What
 * arrived meanwhile must be processed afterwards, as it is after an outage.
 */
class ReadOnlyDatabaseRecoveryTest extends AbstractDistTest {

    static ConfigurableApplicationContext orchestrator;

    @BeforeAll
    static void startPod() {
        DistInfra.ensureWorkerStarted();
        orchestrator = DistInfra.startOrchestrator(Map.of());
    }

    @AfterAll
    static void stopPod() {
        readOnly(false);
        if (orchestrator != null) {
            orchestrator.close();
        }
    }

    static void readOnly(boolean on) {
        try (var con = DriverManager.getConnection(DistInfra.jdbcUrlFor("postgres"), DistInfra.postgresUsername(), DistInfra.postgresPassword());
             var st = con.createStatement()) {
            st.execute("SET default_transaction_read_only = off");
            st.execute("ALTER SYSTEM SET default_transaction_read_only = " + (on ? "on" : "off"));
            st.execute("SELECT pg_reload_conf()");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void whatArrivesWhileTheDatabaseIsReadOnlyIsProcessedAfterwards() throws Exception {
        createProcess("dist-sequential-3", "ro-before");
        awaitProcessCompleted("ro-before");
        readOnly(true);
        for (int i = 0; i < 5; i++) {
            createProcess("dist-sequential-3", "ro-" + i);
        }
        Thread.sleep(8000);
        readOnly(false);
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            for (int i = 0; i < 5; i++) {
                assertThat(processStatus("ro-" + i)).contains("COMPLETED");
            }
        });
    }
}
