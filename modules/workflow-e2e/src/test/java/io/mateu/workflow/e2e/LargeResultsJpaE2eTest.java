package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.Definitions;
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
        // Not sent to the server, which would cut the connection, now and then before its driver has read why: that
        // reads like an outage, and the task was sent again until the reason came through.
        assertThat(worker.invocationsOf("s3")).isEqualTo(1);
        assertThat(step("docs", "s3").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(logs.findByProcessId(process("docs").getId())).anySatisfy(line ->
                assertThat(line.getMessage()).contains("WORKER_REPLY_REJECTED").contains("max_allowed_packet"));
    }

    @Autowired WorkflowDefinitionRepository definitions;

    /**
     * Nobody returned too much here: it is the engine that puts three results of 7 MB together in one variable, more
     * than MariaDB takes and, on the others, than the engine itself could read back.
     */
    @Test
    void aForEachWhoseCollectedResultsTheDatabaseCannotStoreFails() throws Exception {
        Definitions.deploy(definitions, """
                id: big-each
                name: Documents of each room
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: doc, type: ACTION, name: d, topic: w, preconditionStepId: start, forEach: {items: rooms, mode: sequential, output: docs}}
                  - {id: end, type: END, name: e, preconditionStepId: doc}
                """);
        worker.on("doc", TestWorker.succeed(IntStream.range(0, 7)
                .mapToObj(i -> TestWorker.var("doc" + i, "x".repeat(1_000_000))).toArray(Variable[]::new)));
        createProcess("big-each", "each", new io.mateu.workflow.dtos.Variable("rooms", "[1,2,3]"));
        await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(process("each").getStatus()).isIn(ProcessStatus.COMPLETED, ProcessStatus.ERROR));

        assertThat(worker.invocationsOf("doc")).isEqualTo(3);
        assertThat(process("each").getStatus()).isEqualTo(ProcessStatus.ERROR);
        assertThat(logs.findByProcessId(process("each").getId())).anySatisfy(line -> assertThat(line.getMessage())
                .contains("VARIABLES_TOO_LARGE")
                .containsAnyOf("max_allowed_packet", "more than 20000000 characters"));
    }
}
