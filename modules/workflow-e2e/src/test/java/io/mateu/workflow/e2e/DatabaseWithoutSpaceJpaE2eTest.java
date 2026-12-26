package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The database runs out of space for a few seconds and is given more: every process goes on by itself, and none ends in
 * ERROR when its workers finished well. On Oracle, where a user's quota does it without filling a disk.
 */
@EnabledIfSystemProperty(named = "e2e.database", matches = "oracle")
class DatabaseWithoutSpaceJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired Environment environment;

    private void quota(String quota) throws Exception {
        try (var connection = DriverManager.getConnection(System.getProperty("e2e.jdbc.url"),
                System.getProperty("e2e.jdbc.user"), System.getProperty("e2e.jdbc.password"));
             var statement = connection.createStatement()) {
            statement.execute("ALTER USER " + environment.getProperty("spring.datasource.username") + " QUOTA " + quota + " ON USERS");
        }
    }

    @Test
    void everyProcessGoesOnWhenThereIsRoomAgain() throws Exception {
        worker.on("s1", TestWorker.succeed(TestWorker.var("doc", "x".repeat(900_000))));
        createProcess("sequential-3", "before");
        awaitStatus("before", ProcessStatus.COMPLETED);
        var accepted = new ArrayList<String>();
        quota("0");
        try {
            for (int i = 0; i < 4; i++) {
                try {
                    createProcess("sequential-3", "full-" + i);
                    accepted.add("full-" + i);
                } catch (RuntimeException refused) {
                    // its caller was told
                }
            }
            Thread.sleep(5000);
        } finally {
            quota("UNLIMITED");
        }
        assertThat(accepted).isNotEmpty();
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(accepted).allSatisfy(businessKey ->
                assertThat(process(businessKey).getStatus()).isEqualTo(ProcessStatus.COMPLETED)));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_message_entity WHERE status = 'Error'", Integer.class)).isZero();
    }
}
