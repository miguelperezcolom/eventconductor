package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Job;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Kind;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Mode;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Operation;
import io.mateu.workflow.worker.sql.NamedDataSources;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileJobsTest {

    @TempDir Path dir;
    Path inbox;
    Path archive;
    Path exports;
    DriverManagerDataSource dataSource;
    JdbcTemplate jdbc;
    FilesWorkerProperties properties;
    final List<String> recorded = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        inbox = Files.createDirectory(dir.resolve("inbox"));
        archive = Files.createDirectory(dir.resolve("archive"));
        exports = Files.createDirectory(dir.resolve("exports"));
        dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table orders (id int primary key, customer varchar(50), amount decimal(10,2), paid boolean,"
                + " placed date, at timestamp)");
        properties = new FilesWorkerProperties();
        for (var name : List.of("inbox", "archive", "exports")) {
            var location = new FilesWorkerProperties.Location();
            location.setPath(dir.resolve(name).toString());
            properties.getLocations().put(name, location);
        }
    }

    private Map<String, Object> run(String name, Job job, Map<String, Object> variables) throws Exception {
        properties.getJobs().put(name, job);
        return jobs().handler(name).handle(variables, null);
    }

    private FileJobs jobs() {
        return new FileJobs(properties, new NamedDataSources(Map.of(), () -> dataSource),
                (j, outcome, nanos) -> recorded.add(j + ":" + outcome));
    }

    private static Job importJob() {
        var job = new Job();
        job.setKind(Kind.IMPORT);
        job.setLocation("inbox");
        job.setTable("orders");
        job.setRowCountVariable("loaded");
        return job;
    }

    private static TaskFailure failure(ThrowingRunnable call) {
        try {
            call.run();
        } catch (TaskFailure failure) {
            return failure;
        } catch (Exception other) {
            throw new AssertionError("expected a TaskFailure, got " + other, other);
        }
        throw new AssertionError("expected a TaskFailure");
    }

    interface ThrowingRunnable {
        void run() throws Exception;
    }

    // ---------------------------------------------------------------- import

    @Test
    void importConvertsEachValueToItsColumnTypeAndMapsHeaders() throws Exception {
        Files.writeString(inbox.resolve("orders.csv"), """
                Order Id,customer,amount,paid,placed,at
                1,"Smith, J.",10.50,true,2026-11-30,2026-11-30 10:00:00
                2,"Say \"\"hi\"\"",,no,2026-12-01,2026-12-01T09:30:00

                """);
        var job = importJob();
        job.getColumns().put("Order Id", "id");

        var output = run("load-orders", job, Map.of("fileName", "orders.csv"));

        assertThat(output).containsEntry("loaded", 2L);
        var rows = jdbc.queryForList("select * from orders order by id");
        assertThat(rows.get(0)).containsEntry("CUSTOMER", "Smith, J.").containsEntry("PAID", true);
        assertThat(rows.get(0).get("AMOUNT").toString()).isEqualTo("10.50");
        assertThat(rows.get(1)).containsEntry("CUSTOMER", "Say \"hi\"").containsEntry("AMOUNT", null).containsEntry("PAID", false);
        assertThat(recorded).containsExactly("load-orders:completed");
    }

    @Test
    void overwriteReplacesTheTableAndAppendKeepsIt() throws Exception {
        jdbc.update("insert into orders (id, customer) values (99, 'old')");
        Files.writeString(inbox.resolve("a.csv"), "id,customer\n1,a\n");
        var append = importJob();
        run("append", append, Map.of("fileName", "a.csv"));
        assertThat(jdbc.queryForObject("select count(*) from orders", Integer.class)).isEqualTo(2);

        Files.writeString(inbox.resolve("b.csv"), "id,customer\n5,b\n");
        var overwrite = importJob();
        overwrite.setMode(Mode.OVERWRITE);
        run("overwrite", overwrite, Map.of("fileName", "b.csv"));
        assertThat(jdbc.queryForList("select id from orders", Integer.class)).containsExactly(5);
    }

    @Test
    void aGzippedFileWithoutHeaderAndSmallBatchesImports() throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            gzip.write("1;x\r\n2;y\r\n3;z".getBytes(StandardCharsets.UTF_8));
        }
        Files.write(inbox.resolve("o.csv.gz"), bytes.toByteArray());
        var job = importJob();
        job.setHeader(false);
        job.setDelimiter(';');
        job.getColumns().put("1", "id");
        job.getColumns().put("2", "customer");
        job.setBatchSize(2);

        assertThat(run("gz", job, Map.of("fileName", "o.csv.gz"))).containsEntry("loaded", 3L);
        assertThat(jdbc.queryForList("select customer from orders order by id", String.class)).containsExactly("x", "y", "z");
    }

    @Test
    void badRowsAreSkippedUpToMaxErrorsThenTheWholeImportRollsBack() throws Exception {
        Files.writeString(inbox.resolve("bad.csv"), "id,amount\n1,5\nx,6\n3\n4,7\n");
        var tolerant = importJob();
        tolerant.setMaxErrors(2);
        assertThat(run("tolerant", tolerant, Map.of("fileName", "bad.csv"))).containsEntry("loaded", 2L);

        jdbc.update("delete from orders");
        var strict = importJob();
        strict.setMaxErrors(1);
        var failure = failure(() -> run("strict", strict, Map.of("fileName", "bad.csv")));
        assertThat(failure.code()).isEqualTo("BAD_ROWS");
        assertThat(failure.retryable()).isFalse();
        assertThat(failure.getMessage()).contains("line 3: 'x' is not a valid id");
        assertThat(jdbc.queryForObject("select count(*) from orders", Integer.class)).as("rolled back").isZero();
    }

    @Test
    void importVerificationRollsBack() throws Exception {
        Files.writeString(inbox.resolve("one.csv"), "id\n1\n");
        var job = importJob();
        job.setMinRows(2L);

        assertThat(failure(() -> run("verify", job, Map.of("fileName", "one.csv"))).code()).isEqualTo("VERIFICATION_FAILED");
        assertThat(jdbc.queryForObject("select count(*) from orders", Integer.class)).isZero();
        assertThat(recorded).containsExactly("verify:verification_failed");
    }

    @Test
    void importFailuresAreClearAndFinal() throws Exception {
        assertThat(failure(() -> run("missing", importJob(), Map.of("fileName", "nope.csv"))).code()).isEqualTo("FILE_NOT_FOUND");
        assertThat(failure(() -> run("novar", importJob(), Map.of())).code()).isEqualTo("MISSING_PARAMETER");
        assertThat(failure(() -> run("escape", importJob(), Map.of("fileName", "../archive/x.csv"))).code()).isEqualTo("BAD_FILE_NAME");
        assertThat(failure(() -> run("hidden", importJob(), Map.of("fileName", ".secret"))).code()).isEqualTo("BAD_FILE_NAME");

        Files.writeString(inbox.resolve("cols.csv"), "id,nope\n1,2\n");
        assertThat(failure(() -> run("cols", importJob(), Map.of("fileName", "cols.csv"))).getMessage()).contains("do not all exist");

        Files.writeString(inbox.resolve("inject.csv"), "id;drop table orders\n1\n");
        assertThat(failure(() -> run("inject", importJob(), Map.of("fileName", "inject.csv"))).getMessage())
                .contains("is not a column name");

        Files.writeString(inbox.resolve("quote.csv"), "id,customer\n1,\"never closed\n");
        assertThat(failure(() -> run("quote", importJob(), Map.of("fileName", "quote.csv"))).code()).isEqualTo("BAD_FILE");

        Files.writeString(inbox.resolve("empty.csv"), "");
        assertThat(run("empty", importJob(), Map.of("fileName", "empty.csv"))).containsEntry("loaded", 0L);
    }

    @Test
    void aCancelledImportStopsAndRollsBack() throws Exception {
        Files.writeString(inbox.resolve("c.csv"), "id\n1\n2\n3\n");
        var job = importJob();
        job.setBatchSize(1);
        properties.getJobs().put("cancel", job);

        var failure = failure(() -> jobs().handler("cancel").handle(Map.of("fileName", "c.csv"), cancelledAfter(1)));

        assertThat(failure.code()).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("select count(*) from orders", Integer.class)).isZero();
    }

    @Test
    void typedValues() {
        assertThat(ImportJob.typed("7", java.sql.Types.BIGINT)).isEqualTo(7L);
        assertThat(ImportJob.typed("1", java.sql.Types.BIT)).isEqualTo(true);
        assertThat(ImportJob.typed("2026-01-02T03:04:05+01:00", java.sql.Types.TIMESTAMP_WITH_TIMEZONE).toString())
                .isEqualTo("2026-01-02T03:04:05+01:00");
        assertThat(ImportJob.typed(" keep ", java.sql.Types.VARCHAR)).isEqualTo(" keep ");
        assertThat(ImportJob.typed("", java.sql.Types.VARCHAR)).isNull();
        assertThatThrownBy(() -> ImportJob.typed("maybe", java.sql.Types.BOOLEAN)).isInstanceOf(IllegalArgumentException.class);
    }

    // ---------------------------------------------------------------- extract

    private static Job extractJob() {
        var job = new Job();
        job.setKind(Kind.EXTRACT);
        job.setLocation("exports");
        job.setSql("select id, customer, amount from orders where amount >= :min order by id");
        job.setParameters(List.of("min:number"));
        job.setFileName("orders-${runDate}.csv");
        job.setRowCountVariable("extracted");
        return job;
    }

    @Test
    void extractWritesTheRowsToANamedFileAtomically() throws Exception {
        jdbc.update("insert into orders (id, customer, amount) values (1, 'Smith, J.', 10.50), (2, 'b', 1), (3, null, 20)");

        var output = run("export", extractJob(), Map.of("min", "5", "runDate", "2026-12-01"));

        assertThat(output).containsEntry("fileName", "orders-2026-12-01.csv").containsEntry("extracted", 2L);
        assertThat(Files.readString(exports.resolve("orders-2026-12-01.csv")))
                .isEqualTo("id,customer,amount\r\n1,\"Smith, J.\",10.50\r\n3,,20.00\r\n");
        try (var files = Files.list(exports)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactly("orders-2026-12-01.csv");
        }
    }

    @Test
    void anEmptyExtractStillHasItsHeaderAndGzipWorks() throws Exception {
        var job = extractJob();
        job.setGzip(true);

        var output = run("gz", job, Map.of("min", "0", "runDate", "x"));

        assertThat(output).containsEntry("fileName", "orders-x.csv.gz").containsEntry("extracted", 0L);
        try (var in = new GZIPInputStream(Files.newInputStream(exports.resolve("orders-x.csv.gz")))) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("id,customer,amount\r\n");
        }
    }

    @Test
    void aRejectedExtractLeavesNothingBehind() throws Exception {
        var job = extractJob();
        job.setMinRows(1L);

        assertThat(failure(() -> run("empty", job, Map.of("min", "0", "runDate", "x"))).code()).isEqualTo("VERIFICATION_FAILED");
        try (var files = Files.list(exports)) {
            assertThat(files).isEmpty();
        }
        assertThat(failure(() -> run("escape", extractJob(), Map.of("min", "0", "runDate", "../../etc/x"))).code())
                .isEqualTo("BAD_FILE_NAME");
        assertThat(failure(() -> run("novar", extractJob(), Map.of("min", "0"))).code()).isEqualTo("MISSING_PARAMETER");
    }

    @Test
    void aCancelledExtractLeavesNothingBehind() throws Exception {
        jdbc.batchUpdate("insert into orders (id, amount) values (?, 1)",
                java.util.stream.IntStream.range(0, 10_001).mapToObj(i -> new Object[]{i}).toList());
        properties.getJobs().put("big", extractJob());

        var failure = failure(() -> jobs().handler("big").handle(Map.of("min", "0", "runDate", "x"), cancelledAfter(0)));

        assertThat(failure.code()).isEqualTo("CANCELLED");
        try (var files = Files.list(exports)) {
            assertThat(files).isEmpty();
        }
    }

    /** The part file had a fixed name, so a link with that name made the extract overwrite whatever it pointed at. */
    @Test
    void anExtractDoesNotWriteThroughALinkLeftInItsLocation() throws Exception {
        jdbc.update("insert into orders (id, amount) values (1, 1)");
        var outside = Files.writeString(dir.resolve("outside.txt"), "KEEP");
        Files.createSymbolicLink(exports.resolve(".orders-x.csv.part"), outside);

        run("export", extractJob(), Map.of("min", "0", "runDate", "x"));

        assertThat(outside).hasContent("KEEP");
        assertThat(exports.resolve("orders-x.csv")).content().contains("1.00");
    }

    /** Two runs for the same file shared one part file: the second truncated it under the first. */
    @Test
    void anExtractLeavesThePartFileOfAnotherRunAlone() throws Exception {
        Files.writeString(exports.resolve(".orders-x.csv.part"), "another run, half way");

        run("export", extractJob(), Map.of("min", "0", "runDate", "x"));

        assertThat(exports.resolve(".orders-x.csv.part")).hasContent("another run, half way");
        var target = exports.resolve("orders-x.csv");
        assertThat(FileJob.partFor(target)).isNotEqualTo(FileJob.partFor(target))
                .extracting(Path::getParent).isEqualTo(exports);
    }

    // ---------------------------------------------------------------- transfer

    private static Job transferJob(Operation operation) {
        var job = new Job();
        job.setKind(Kind.TRANSFER);
        job.setLocation("inbox");
        job.setTo("archive");
        job.setOperation(operation);
        return job;
    }

    @Test
    void moveIsIdempotentForARedelivery() throws Exception {
        Files.writeString(inbox.resolve("a.csv"), "x");
        var job = transferJob(Operation.MOVE);

        run("archive", job, Map.of("fileName", "a.csv"));
        assertThat(inbox.resolve("a.csv")).doesNotExist();
        assertThat(archive.resolve("a.csv")).hasContent("x");

        run("archive-again", job, Map.of("fileName", "a.csv"));
        assertThat(archive.resolve("a.csv")).hasContent("x");
    }

    @Test
    void copyKeepsTheSourceAndAnExistingTargetNeedsReplace() throws Exception {
        Files.writeString(inbox.resolve("a.csv"), "new");
        Files.writeString(archive.resolve("a.csv"), "old");
        var job = transferJob(Operation.COPY);

        assertThat(failure(() -> run("copy", job, Map.of("fileName", "a.csv"))).code()).isEqualTo("FILE_EXISTS");

        job.setReplace(true);
        run("copy-replace", job, Map.of("fileName", "a.csv"));
        assertThat(archive.resolve("a.csv")).hasContent("new");
        assertThat(inbox.resolve("a.csv")).hasContent("new");

        var move = transferJob(Operation.MOVE);
        move.setReplace(true);
        Files.writeString(inbox.resolve("a.csv"), "newest");
        run("move-replace", move, Map.of("fileName", "a.csv"));
        assertThat(archive.resolve("a.csv")).hasContent("newest");
    }

    @Test
    void transferFailures() throws Exception {
        assertThat(failure(() -> run("none", transferJob(Operation.COPY), Map.of("fileName", "ghost.csv"))).code())
                .isEqualTo("FILE_NOT_FOUND");
        Files.delete(archive);
        Files.writeString(inbox.resolve("a.csv"), "x");
        var unavailable = failure(() -> run("unmounted", transferJob(Operation.MOVE), Map.of("fileName", "a.csv")));
        assertThat(unavailable.code()).isEqualTo("LOCATION_UNAVAILABLE");
        assertThat(unavailable.retryable()).as("a volume can come back").isTrue();
    }

    // ---------------------------------------------------------------- configuration

    @Test
    void misconfigurationStopsTheStartup() {
        var noKind = new Job();
        noKind.setLocation("inbox");
        expectStartupFailure("no-kind", noKind, "kind is required");

        var badName = importJob();
        expectStartupFailure("Bad", badName, "lower case letters");

        var unknownLocation = importJob();
        unknownLocation.setLocation("nowhere");
        expectStartupFailure("loc", unknownLocation, "'nowhere'");

        var badTable = importJob();
        badTable.setTable("orders; drop table orders");
        expectStartupFailure("table", badTable, "must be a table name");

        var badColumn = importJob();
        badColumn.getColumns().put("a", "x y");
        expectStartupFailure("column", badColumn, "must be a column name");

        var noHeader = importJob();
        noHeader.setHeader(false);
        expectStartupFailure("no-header", noHeader, "needs 'columns'");

        var batch = importJob();
        batch.setBatchSize(0);
        expectStartupFailure("batch", batch, "batchSize");

        var ds = importJob();
        ds.setDatasource("crm");
        expectStartupFailure("ds", ds, "datasource 'crm'");

        var noSql = extractJob();
        noSql.setSql(null);
        expectStartupFailure("no-sql", noSql, "sql is required");

        var noFile = extractJob();
        noFile.setFileName(" ");
        expectStartupFailure("no-file", noFile, "fileName is required");

        var badTo = transferJob(Operation.MOVE);
        badTo.setTo("nowhere");
        expectStartupFailure("to", badTo, "'nowhere'");

        properties.getLocations().get("inbox").setPath(" ");
        expectStartupFailure("path", importJob(), "path is required");
    }

    private void expectStartupFailure(String name, Job job, String message) {
        properties.getJobs().clear();
        properties.getJobs().put(name, job);
        assertThatThrownBy(this::jobs).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
        properties.getJobs().clear();
    }

    @Test
    void eachJobIsATaskOnTheFilesTopic() {
        properties.getJobs().put("archive", transferJob(Operation.MOVE));
        var registration = jobs().registration("archive");
        assertThat(registration.ref()).isEqualTo("files-archive@1");
        assertThat(registration.topic()).isEqualTo("file-jobs");
        assertThat(jobs().names()).containsExactly("archive");
        assertThatThrownBy(() -> jobs().registration("nope")).hasMessageContaining("no file job");
    }

    private static TaskContext cancelledAfter(int checks) {
        return new TaskContext() {
            int asked;
            public String taskExecutionId() { return "t"; }
            public String processId() { return "p"; }
            public String workflowDefinitionId() { return "d"; }
            public String stepId() { return "s"; }
            public boolean isCancelled() { return ++asked > checks; }
            public void progress(String message) { }
        };
    }
}
