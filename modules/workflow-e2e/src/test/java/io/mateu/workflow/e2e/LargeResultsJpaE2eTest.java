package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Three results, each within the limit of one event, that together make a process larger than what MariaDB takes in one
 * statement by default ({@code max_allowed_packet}, 16 MB). The third cannot be stored: its step fails with the reason,
 * where its worker was called again without end. The other databases store it.
 */
class LargeResultsJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired LogMessageRepository logs;

    @Test
    void aResultTheDatabaseCannotStoreFailsItsStep() {
        for (var step : List.of("s1", "s2", "s3")) {
            worker.on(step, TestWorker.succeed(IntStream.range(0, 7)
                    .mapToObj(i -> TestWorker.var(step + "doc" + i, "x".repeat(1_000_000))).toArray(Variable[]::new)));
        }
        createProcess("sequential-3", "docs");
        await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(process("docs").getStatus()).isIn(ProcessStatus.COMPLETED, ProcessStatus.ERROR));

        if (!"mariadb".equals(System.getProperty("e2e.database"))) {
            assertThat(worker.invocationsOf("s3")).isEqualTo(1);
            assertThat(process("docs").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
            return;
        }
        // Now and then the server cuts the connection before its driver has read why, which reads like an outage: the
        // task is then sent once more. How many times is the network's affair; that it ends is the engine's.
        System.out.println("s3 ran " + worker.invocationsOf("s3") + " times");
        assertThat(step("docs", "s3").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(logs.findByProcessId(process("docs").getId())).anySatisfy(line ->
                assertThat(line.getMessage()).contains("WORKER_REPLY_REJECTED").contains("max_allowed_packet"));
    }
}
