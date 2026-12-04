package io.mateu.workflow.e2e;

import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.worker.api.Cancellations;
import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskReplySink;
import io.mateu.workflow.worker.sql.SqlJobs;
import io.mateu.workflow.worker.sql.SqlWorkerProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * worker-sql end to end: an ordinary ACTION step names a SQL job configured on the worker side
 * ({@code sql-build-segment@1}); the real job runs through the worker runtime's TaskDispatcher (as
 * worker-embedded does) against its own database, its row count lands in the process and drives the
 * branch — and a failed verification fails the step at once, unretried, with nothing committed.
 */
class SqlJobE2eTest extends AbstractE2eTest {

    JdbcTemplate crm;
    TaskDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:crm-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        crm = new JdbcTemplate(dataSource);
        crm.execute("create table customers (id int, email varchar(100), country varchar(2))");
        crm.execute("create table segment (id int, email varchar(100))");
        crm.update("insert into customers values (1, 'a@x.com', 'ES'), (2, 'b@x.com', 'ES'), (3, 'c@x.com', 'FR')");

        var properties = new SqlWorkerProperties();
        var job = new SqlWorkerProperties.Job();
        job.setSql("insert into segment select id, email from customers where country = :country");
        job.setParameters(List.of("country"));
        var target = new SqlWorkerProperties.Target();
        target.setTable("segment");
        target.setMode(SqlWorkerProperties.TargetMode.OVERWRITE);
        job.setTarget(target);
        job.setRowCountVariable("vipCount");
        var verify = new SqlWorkerProperties.Verify();
        verify.setMinRows(1L);
        job.setVerify(verify);
        properties.getJobs().put("build-segment", job);
        var jobs = new SqlJobs(properties, () -> dataSource, new DefaultResourceLoader(), null);

        var sink = new TaskReplySink() {
            public void running(TaskExecutionRequested task) { }
            public void completed(TaskExecutionRequested task, List<Variable> variables) {
                updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(task.taskExecutionId(),
                        variables.stream().map(v -> new io.mateu.workflow.domain.aggregates.Variable(v.name(), v.value())).toList(),
                        "", StepExecutionStatus.COMPLETED));
            }
            public void failed(TaskExecutionRequested task, List<Variable> variables, String reason) {
                updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(task.taskExecutionId(),
                        List.of(), reason, StepExecutionStatus.ERROR));
            }
        };
        dispatcher = new TaskDispatcher(new TaskRegistry(List.of(jobs.registration("build-segment"))),
                sink, Cancellations.NONE, new com.fasterxml.jackson.databind.ObjectMapper(), true);
        worker.on("segment", (request, callback, invocation) -> dispatcher.dispatch(request));
        worker.on("big", TestWorker.succeed());
        worker.on("small", TestWorker.succeed());
    }

    @Test
    void theRowCountLandsInTheProcessAndDrivesTheBranch() {
        createProcess("sql-segment", "sql-1", new Variable("country", "ES"));

        var process = process("sql-1");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(process.getVariables()).extracting("name", "value")
                .contains(org.assertj.core.groups.Tuple.tuple("vipCount", "2"));
        assertThat(worker.invocationsOf("big")).isEqualTo(1);
        assertThat(worker.invocationsOf("small")).isZero();
        assertThat(crm.queryForObject("select count(*) from segment", Integer.class)).isEqualTo(2);
    }

    @Test
    void aFailedVerificationFailsTheStepWithoutRetries() {
        createProcess("sql-segment", "sql-2", new Variable("country", "DE"));

        assertThat(step("sql-2", "segment").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(worker.invocationsOf("segment")).as("retries: 2, but a verification is final").isEqualTo(1);
        assertThat(errorsOf("sql-2")).anyMatch(error -> error.contains("VERIFICATION_FAILED"));
        assertThat(worker.invocationsOf("big") + worker.invocationsOf("small")).isZero();
    }
}
