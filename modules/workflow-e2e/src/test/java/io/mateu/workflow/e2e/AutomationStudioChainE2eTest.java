package io.mateu.workflow.e2e;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.trigger.files.FileDropPoller;
import io.mateu.workflow.trigger.files.FileDropProperties;
import io.mateu.workflow.worker.api.Cancellations;
import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskReplySink;
import io.mateu.workflow.worker.files.FileJobs;
import io.mateu.workflow.worker.files.FileLocations;
import io.mateu.workflow.worker.files.FilesWorkerProperties;
import io.mateu.workflow.worker.mail.MailWorkerAutoConfiguration.MailTemplates;
import io.mateu.workflow.worker.mail.MailWorkerProperties;
import io.mateu.workflow.worker.sql.NamedDataSources;
import io.mateu.workflow.worker.sql.SqlJobs;
import io.mateu.workflow.worker.sql.SqlWorkerProperties;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The "Coming from Automation Studio" guide's example, end to end through the real engine: a file dropped
 * in a watched directory starts the process (trigger-files), which imports it (worker-files), archives it,
 * builds a segment with SQL (worker-sql), and — only when the segment is not empty — extracts it to a CSV
 * (worker-files) and emails it (worker-mail). The jobs are configured as an application would, in
 * properties objects, and served through the worker runtime's TaskDispatcher.
 */
class AutomationStudioChainE2eTest extends AbstractE2eTest {

    @TempDir Path dir;
    @Autowired InboundEventService inbound;

    Path inbox;
    Path archive;
    Path exports;
    JdbcTemplate db;
    FileDropPoller drops;
    final List<MimeMessage> mails = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        inbox = Files.createDirectory(dir.resolve("inbox"));
        archive = Files.createDirectory(dir.resolve("archive"));
        exports = Files.createDirectory(dir.resolve("exports"));
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:as-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        db = new JdbcTemplate(dataSource);
        db.execute("create table partner_orders (id int, customer varchar(50), amount decimal(10,2))");
        db.execute("create table big_orders (id int, customer varchar(50), amount decimal(10,2))");
        var dataSources = new NamedDataSources(Map.of(), () -> dataSource);

        // workflow.files.*
        var files = new FilesWorkerProperties();
        for (var name : List.of("inbox", "archive", "exports")) {
            var location = new FilesWorkerProperties.Location();
            location.setPath(dir.resolve(name).toString());
            files.getLocations().put(name, location);
        }
        var load = new FilesWorkerProperties.Job();
        load.setKind(FilesWorkerProperties.Kind.IMPORT);
        load.setLocation("inbox");
        load.setTable("partner_orders");
        load.setMode(FilesWorkerProperties.Mode.OVERWRITE);
        load.setRowCountVariable("loaded");
        files.getJobs().put("load-partner-orders", load);
        var move = new FilesWorkerProperties.Job();
        move.setKind(FilesWorkerProperties.Kind.TRANSFER);
        move.setLocation("inbox");
        move.setTo("archive");
        files.getJobs().put("archive-partner-orders", move);
        var export = new FilesWorkerProperties.Job();
        export.setKind(FilesWorkerProperties.Kind.EXTRACT);
        export.setLocation("exports");
        export.setSql("select id, customer, amount from big_orders order by amount desc");
        export.setFileName("big-orders-${fileName}");
        export.setOutputFileVariable("exportFile");
        export.setRowCountVariable("exported");
        files.getJobs().put("export-big-orders", export);
        var fileJobs = new FileJobs(files, dataSources, null);

        // workflow.sql.*
        var sql = new SqlWorkerProperties();
        var segment = new SqlWorkerProperties.Job();
        segment.setSql("insert into big_orders select id, customer, amount from partner_orders where amount >= :minAmount");
        segment.setParameters(List.of("minAmount:number"));
        var target = new SqlWorkerProperties.Target();
        target.setTable("big_orders");
        target.setMode(SqlWorkerProperties.TargetMode.OVERWRITE);
        segment.setTarget(target);
        segment.setRowCountVariable("bigOrders");
        sql.getJobs().put("build-big-orders", segment);
        var sqlJobs = new SqlJobs(sql, () -> dataSource, new DefaultResourceLoader(), null);

        // workflow.mail.*
        var mail = new MailWorkerProperties();
        mail.setFrom("automations@acme.com");
        mail.getAllowedDomains().add("acme.com");
        var ready = new MailWorkerProperties.Template();
        ready.setTo("sales@acme.com");
        ready.setSubject("${bigOrders} big orders in ${fileName}");
        ready.setBody("Attached: the big orders of today's partner file.");
        var attach = new MailWorkerProperties.Attachment();
        attach.setLocation("exports");
        attach.setFileVariable("exportFile");
        ready.setAttach(attach);
        mail.getTemplates().put("big-orders-ready", ready);
        var sender = new JavaMailSenderImpl() {
            @Override
            public void send(MimeMessage... messages) {
                mails.addAll(List.of(messages));
            }
        };
        var mailTemplates = new MailTemplates(mail, sender, new FileLocations(files.getLocations()));

        List<TaskRegistration<?, ?>> registrations = List.of(
                fileJobs.registration("load-partner-orders"), fileJobs.registration("archive-partner-orders"),
                fileJobs.registration("export-big-orders"), sqlJobs.registration("build-big-orders"),
                mailTemplates.registration("big-orders-ready"));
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
        var dispatcher = new TaskDispatcher(new TaskRegistry(registrations), sink, Cancellations.NONE, new ObjectMapper(), true);
        for (var step : List.of("load", "archive", "segment", "export", "notify")) {
            worker.on(step, (request, callback, invocation) -> dispatcher.dispatch(request));
        }

        // workflow.files.drops.*
        var drop = new FileDropProperties.Drop();
        drop.setPath(inbox.toString());
        drop.setPattern("*.csv");
        drop.setSettle(Duration.ofSeconds(5));
        drop.setLocation("inbox");
        drops = new FileDropPoller(Map.of("partner-orders", drop), inbound::receive);
    }

    private void dropFile(String name, String content) throws Exception {
        var file = Files.writeString(inbox.resolve(name), content);
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minusSeconds(60)));
    }

    @Test
    void aDroppedFileIsImportedArchivedSegmentedExportedAndEmailed() throws Exception {
        dropFile("orders-1201.csv", "id,customer,amount\n1,Smith,250.00\n2,Jones,20.00\n3,Brown,100\n");

        assertThat(drops.runOnce()).isEqualTo(1);

        var process = process("partner-orders-1201.csv");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(process.getVariables()).extracting("name", "value").contains(
                org.assertj.core.groups.Tuple.tuple("loaded", "3"),
                org.assertj.core.groups.Tuple.tuple("bigOrders", "2"),
                org.assertj.core.groups.Tuple.tuple("exportFile", "big-orders-orders-1201.csv"));
        assertThat(inbox.resolve("orders-1201.csv")).doesNotExist();
        assertThat(archive.resolve("orders-1201.csv")).exists();
        assertThat(exports.resolve("big-orders-orders-1201.csv"))
                .hasContent("id,customer,amount\r\n1,Smith,250.00\r\n3,Brown,100.00");
        assertThat(mails).hasSize(1);
        assertThat(mails.get(0).getSubject()).isEqualTo("2 big orders in orders-1201.csv");
    }

    @Test
    void anEmptySegmentSkipsTheExportAndTheEmail() throws Exception {
        dropFile("orders-1202.csv", "id,customer,amount\n1,Smith,5\n");

        drops.runOnce();

        var name = "partner-orders-1202.csv";
        assertThat(process(name).getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(worker.invocationsOf("export")).isZero();
        assertThat(worker.invocationsOf("notify")).isZero();
        assertThat(archive.resolve("orders-1202.csv")).exists();
        assertThat(mails).isEmpty();
    }
}
