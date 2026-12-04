package io.mateu.workflow.e2e;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.worker.api.Cancellations;
import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskReplySink;
import io.mateu.workflow.worker.files.FileJobs;
import io.mateu.workflow.worker.files.FilesWorkerProperties;
import io.mateu.workflow.worker.sql.NamedDataSources;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * worker-files end to end: two ordinary ACTION steps name file jobs configured on the worker side — an
 * import of a CSV into a table, then a move of the file to the archive — run through the worker runtime's
 * TaskDispatcher (as worker-embedded does). A file with bad rows fails the import at once, unretried,
 * imports nothing and stays in the inbox.
 */
class FileJobE2eTest extends AbstractE2eTest {

    @TempDir Path dir;
    Path inbox;
    Path archive;
    JdbcTemplate staging;

    @BeforeEach
    void setUp() throws Exception {
        inbox = Files.createDirectory(dir.resolve("inbox"));
        archive = Files.createDirectory(dir.resolve("archive"));
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:staging-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        staging = new JdbcTemplate(dataSource);
        staging.execute("create table staging_orders (id int, customer varchar(50), amount decimal(10,2))");

        var properties = new FilesWorkerProperties();
        for (var name : List.of("inbox", "archive")) {
            var location = new FilesWorkerProperties.Location();
            location.setPath(dir.resolve(name).toString());
            properties.getLocations().put(name, location);
        }
        var load = new FilesWorkerProperties.Job();
        load.setKind(FilesWorkerProperties.Kind.IMPORT);
        load.setLocation("inbox");
        load.setTable("staging_orders");
        load.setMode(FilesWorkerProperties.Mode.OVERWRITE);
        load.setRowCountVariable("loaded");
        properties.getJobs().put("load-orders", load);
        var move = new FilesWorkerProperties.Job();
        move.setKind(FilesWorkerProperties.Kind.TRANSFER);
        move.setLocation("inbox");
        move.setTo("archive");
        properties.getJobs().put("archive-orders", move);
        var jobs = new FileJobs(properties, new NamedDataSources(Map.of(), () -> dataSource), null);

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
        var dispatcher = new TaskDispatcher(new TaskRegistry(List.of(jobs.registration("load-orders"),
                jobs.registration("archive-orders"))), sink, Cancellations.NONE, new ObjectMapper(), true);
        worker.on("load", (request, callback, invocation) -> dispatcher.dispatch(request));
        worker.on("archive", (request, callback, invocation) -> dispatcher.dispatch(request));
    }

    @Test
    void theFileIsImportedThenArchived() throws Exception {
        Files.writeString(inbox.resolve("orders-1.csv"), "id,customer,amount\n1,Smith,10.50\n2,Jones,3\n");

        createProcess("file-load", "files-1", new Variable("fileName", "orders-1.csv"));

        var process = process("files-1");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(process.getVariables()).extracting("name", "value")
                .contains(org.assertj.core.groups.Tuple.tuple("loaded", "2"));
        assertThat(staging.queryForObject("select count(*) from staging_orders", Integer.class)).isEqualTo(2);
        assertThat(inbox.resolve("orders-1.csv")).doesNotExist();
        assertThat(archive.resolve("orders-1.csv")).exists();
    }

    @Test
    void aBadFileFailsTheImportWithoutRetriesAndStaysInTheInbox() throws Exception {
        Files.writeString(inbox.resolve("orders-2.csv"), "id,customer,amount\none,Smith,10.50\n");

        createProcess("file-load", "files-2", new Variable("fileName", "orders-2.csv"));

        assertThat(step("files-2", "load").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(worker.invocationsOf("load")).as("retries: 2, but bad rows are final").isEqualTo(1);
        assertThat(errorsOf("files-2")).anyMatch(error -> error.contains("BAD_ROWS"));
        assertThat(worker.invocationsOf("archive")).isZero();
        assertThat(staging.queryForObject("select count(*) from staging_orders", Integer.class)).isZero();
        assertThat(inbox.resolve("orders-2.csv")).exists();
    }
}
