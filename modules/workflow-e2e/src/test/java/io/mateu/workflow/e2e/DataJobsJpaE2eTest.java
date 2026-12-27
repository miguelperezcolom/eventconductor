package io.mateu.workflow.e2e;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.worker.api.Cancellations;
import io.mateu.workflow.worker.api.ReplyNotAcceptedException;
import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskReplySink;
import io.mateu.workflow.worker.files.FileJobs;
import io.mateu.workflow.worker.files.FilesWorkerProperties;
import io.mateu.workflow.worker.sql.NamedDataSources;
import io.mateu.workflow.worker.sql.SqlJobs;
import io.mateu.workflow.worker.sql.SqlWorkerProperties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * SQL and file jobs where the database decides: on H2 by default, and with {@code -De2e.database} on
 * PostgreSQL, MariaDB and Oracle, as {@link io.mateu.workflow.e2e.support.VendorDatabaseInitializer} says.
 * The jobs run as an ordinary user who owns no table and may only read, insert and delete.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DataJobsJpaE2eTest {

    static final String DATABASE = System.getProperty("e2e.database", "h2");
    static final String ID = UUID.randomUUID().toString().substring(0, 8);
    static final String OWNER = "data_" + ID;
    static final String USER = "etl_" + ID;
    static final String PASSWORD = "Test_" + ID;

    static DriverManagerDataSource admin;
    static DriverManagerDataSource owner;
    static DriverManagerDataSource user;
    static JdbcTemplate db;

    @TempDir Path dir;

    @BeforeAll
    static void database() {
        var url = DATABASE.equals("h2") ? "jdbc:h2:mem:jobs-" + ID + ";DB_CLOSE_DELAY=-1" : System.getProperty("e2e.jdbc.url");
        admin = new DriverManagerDataSource(url, System.getProperty("e2e.jdbc.user", "sa"), System.getProperty("e2e.jdbc.password", ""));
        var sys = new JdbcTemplate(admin);
        owner = admin;
        switch (DATABASE) {
            case "postgres" -> sys.execute("create user " + USER + " password '" + PASSWORD + "'");
            case "mariadb" -> {
                sys.execute("create user " + USER + " identified by '" + PASSWORD + "'");
                sys.execute("grant select on *.* to " + USER); // the sequences the tests count with are tables there
            }
            case "oracle" -> {
                sys.execute("create user " + OWNER + " identified by \"" + PASSWORD + "\" quota unlimited on users");
                sys.execute("grant create session, create table to " + OWNER);
                sys.execute("create user " + USER + " identified by \"" + PASSWORD + "\"");
                sys.execute("grant create session to " + USER);
                owner = new DriverManagerDataSource(url, OWNER, PASSWORD);
            }
            default -> sys.execute("create user " + USER + " password '" + PASSWORD + "'");
        }
        user = new DriverManagerDataSource(url.replace(";DB_CLOSE_DELAY=-1", ""), USER, PASSWORD); // H2: the admin's to set
        db = new JdbcTemplate(owner);
    }

    @AfterAll
    static void dropUsers() {
        if (DATABASE.equals("oracle")) {
            new JdbcTemplate(admin).execute("drop user " + USER);
            new JdbcTemplate(admin).execute("drop user " + OWNER + " cascade");
        } else {
            new JdbcTemplate(admin).execute("drop user " + USER);
        }
    }

    final List<String> tables = new ArrayList<>();

    /** A table of the owner's the jobs' user may read, insert into and delete from; answers its name. */
    private String table(String name, String columns) {
        var table = name + "_" + ID;
        db.execute("create table " + table + " (" + columns + ")");
        tables.add(table);
        db.execute("grant select, insert, delete on " + table + " to " + USER);
        return DATABASE.equals("oracle") ? OWNER + "." + table : table;
    }

    @AfterEach
    void dropTables() {
        tables.forEach(table -> db.execute("drop table " + table));
    }

    private int count(String table) {
        return db.queryForObject("select count(*) from " + table, Integer.class);
    }

    // ------------------------------------------------------------------ jobs

    static class Sink implements TaskReplySink {
        final Map<String, String> out = new ConcurrentHashMap<>();
        final List<String> failures = new CopyOnWriteArrayList<>();

        public void running(TaskExecutionRequested task) { }

        public void completed(TaskExecutionRequested task, List<Variable> variables) {
            variables.stream().filter(v -> v.value() != null).forEach(v -> out.put(v.name(), v.value()));
        }

        public void failed(TaskExecutionRequested task, List<Variable> variables, String reason) {
            failures.add(reason);
        }
    }

    static Sink run(TaskRegistration<?, ?> registration, Variable... variables) {
        var sink = new Sink();
        new TaskDispatcher(new TaskRegistry(List.of(registration)), sink, Cancellations.NONE, new ObjectMapper(), true)
                .dispatch(new TaskExecutionRequested(UUID.randomUUID().toString(), "p", "w", "s",
                        registration.id() + "@1", List.of(variables), 1));
        return sink;
    }

    static SqlJobs sql(DataSource dataSource, String sql, Consumer<SqlWorkerProperties.Job> with) {
        var job = new SqlWorkerProperties.Job();
        job.setSql(sql);
        with.accept(job);
        var properties = new SqlWorkerProperties();
        properties.getJobs().put("j", job);
        return new SqlJobs(properties, () -> dataSource, new DefaultResourceLoader(), null);
    }

    static Sink first(String sql, List<String> parameters, Variable... variables) {
        return run(sql(user, sql, j -> {
            j.setResult(SqlWorkerProperties.Result.FIRST);
            j.setParameters(parameters);
        }).registration("j"), variables);
    }

    static FileJobs files(Path dir, Consumer<FilesWorkerProperties.Job> with) {
        var job = new FilesWorkerProperties.Job();
        job.setLocation("files");
        with.accept(job);
        var location = new FilesWorkerProperties.Location();
        location.setPath(dir.toString());
        var properties = new FilesWorkerProperties();
        properties.getLocations().put("files", location);
        properties.getJobs().put("j", job);
        return new FileJobs(properties, new NamedDataSources(Map.of(), () -> user), null);
    }

    static Consumer<SqlWorkerProperties.Job> overwriting(String table) {
        return j -> {
            var target = new SqlWorkerProperties.Target();
            target.setTable(table);
            target.setMode(SqlWorkerProperties.TargetMode.OVERWRITE);
            j.setTarget(target);
        };
    }

    private static final String FROM_DUAL = DATABASE.equals("oracle") ? " from dual" : "";

    private static String numbers(int n) {
        return switch (DATABASE) {
            case "postgres" -> "(select i from generate_series(1, " + n + ") i) n";
            case "mariadb" -> "(select seq as i from seq_1_to_" + n + ") n";
            case "oracle" -> "(select level as i from dual connect by level <= " + n + ") n";
            default -> "(select x as i from system_range(1, " + n + ")) n";
        };
    }

    // ------------------------------------------------------------------ overwrite

    /** Stops a job the first time it asks whether it was cancelled, which is after it has emptied its table. */
    static class Stopped implements TaskContext {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);

        void isReachedBy(Future<?> job) throws Exception {
            while (!reached.await(100, TimeUnit.MILLISECONDS)) {
                if (job.isDone()) {
                    job.get(); // it failed before it got there
                    throw new AssertionError("the job ended without asking whether it was cancelled");
                }
            }
        }

        public String taskExecutionId() { return "t"; }
        public String processId() { return "p"; }
        public String workflowDefinitionId() { return "d"; }
        public String stepId() { return "s"; }
        public void progress(String message) { }

        public boolean isCancelled() {
            reached.countDown();
            try {
                return !go.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Runs a job twice, the second while the first is half way; the second must not finish before the first. */
    private static void twiceAtOnce(TaskHandler<Map<String, Object>, Map<String, Object>> job, Map<String, Object> variables)
            throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var half = new Stopped();
            Future<?> one = pool.submit(() -> job.handle(variables, half));
            half.isReachedBy(one);
            Future<?> two = pool.submit(() -> job.handle(variables, null));
            var waited = false;
            try {
                two.get(1500, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                waited = true;
            }
            half.go.countDown();
            one.get(60, TimeUnit.SECONDS);
            two.get(60, TimeUnit.SECONDS);
            assertThat(waited).as("the second waited for the first").isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @ParameterizedTest(name = "rows already in the table: {0}")
    @CsvSource({"0", "100"})
    void twoOverwritesOfOneTableLeaveOneCopy(int before) throws Exception {
        var segment = table("segment", "id int");
        if (before > 0) {
            db.update("insert into " + segment + " select i from " + numbers(before));
        }
        twiceAtOnce(sql(user, "insert into " + segment + " select i from " + numbers(100), overwriting(segment)).handler("j"), Map.of());

        assertThat(count(segment)).isEqualTo(100);
    }

    /** The same task delivered again while its first run is still at work. */
    @Test
    void anImportDeliveredAgainWhileItRunsLeavesOneCopy() throws Exception {
        var orders = table("orders", "id int");
        Files.writeString(dir.resolve("o.csv"), "id\n1\n2\n3\n");

        twiceAtOnce(files(dir, j -> {
            j.setKind(FilesWorkerProperties.Kind.IMPORT);
            j.setTable(orders);
            j.setMode(FilesWorkerProperties.Mode.OVERWRITE);
            j.setBatchSize(2);
        }).handler("j"), Map.of("fileName", "o.csv"));

        assertThat(count(orders)).isEqualTo(3);
    }

    @Test
    void overwritesOfDifferentTablesDoNotWaitForEachOther() throws Exception {
        var one = table("one", "id int");
        var other = table("other", "id int");
        var half = new Stopped();
        var pool = Executors.newSingleThreadExecutor();
        try {
            var first = pool.submit(() -> sql(user, "insert into " + one + " select 1" + FROM_DUAL, overwriting(one)).handler("j").handle(Map.of(), half));
            half.isReachedBy(first);

            sql(user, "insert into " + other + " select 1" + FROM_DUAL, overwriting(other)).handler("j").handle(Map.of(), null);

            assertThat(first.isDone()).isFalse();
            half.go.countDown();
            first.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count(one) + count(other)).isEqualTo(2);
    }

    /** Its connection stays open, as in a pool: the turn is given up with the job, not with the connection. */
    @Test
    void anOverwriteThatEndsOrFailsLetsTheNextOneIn() throws Exception {
        var segment = table("segment", "id int");
        var pooled = new SingleConnectionDataSource(user.getUrl(), USER, PASSWORD, true);
        try {
            var insert = "insert into " + segment + " select 1" + FROM_DUAL;
            sql(pooled, insert, overwriting(segment)).handler("j").handle(Map.of(), null);
            var failed = run(sql(pooled, insert, overwriting(segment).andThen(j -> {
                var verify = new SqlWorkerProperties.Verify();
                verify.setMinRows(5L);
                j.setVerify(verify);
            })).registration("j"));
            assertThat(failed.failures).singleElement().asString().contains("VERIFICATION_FAILED");

            var next = Executors.newSingleThreadExecutor();
            try {
                next.submit(() -> sql(user, insert, overwriting(segment)).handler("j").handle(Map.of(), null)).get(20, TimeUnit.SECONDS);
            } finally {
                next.shutdownNow();
            }
        } finally {
            pooled.destroy();
        }
        assertThat(count(segment)).isEqualTo(1);
    }

    /** What a transaction sees there is fixed by its first query: the wait must not be one. */
    @Test
    void onPostgresTwoOverwritesInRepeatableReadLeaveOneCopy() throws Exception {
        assumeTrue(DATABASE.equals("postgres"));
        var segment = table("segment", "id int");
        var repeatable = new DriverManagerDataSource(user.getUrl(), USER, PASSWORD);
        var properties = new java.util.Properties();
        properties.put("options", "-c default_transaction_isolation=repeatable\\ read");
        repeatable.setConnectionProperties(properties);

        twiceAtOnce(sql(repeatable, "insert into " + segment + " select i from " + numbers(100), overwriting(segment)).handler("j"), Map.of());

        assertThat(count(segment)).isEqualTo(100);
    }

    /** What ends the wait of a job for the one before it, and how each says so. */
    enum End { CANCELLED, STOPPED, INTERRUPTED, TIMEOUT }

    @ParameterizedTest
    @EnumSource(End.class)
    void aJobThatWaitsForAnotherGivesUpWithNothingWritten(End end) throws Exception {
        var segment = table("segment", "id int");
        var insert = "insert into " + segment + " select 1" + FROM_DUAL;
        var half = new Stopped();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> sql(user, insert, overwriting(segment)).handler("j").handle(Map.of(), half));
            half.isReachedBy(first);

            var jobs = sql(user, insert, overwriting(segment).andThen(j -> {
                if (end == End.TIMEOUT) {
                    j.setQueryTimeout(java.time.Duration.ofSeconds(2));
                }
            }));
            var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
            var context = new Stopped() {
                @Override
                public boolean isCancelled() {
                    reached.countDown();
                    return cancelled.get();
                }
            };
            var waiting = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            var thread = new Thread(() -> {
                try {
                    jobs.handler("j").handle(Map.of(), context);
                } catch (Throwable e) {
                    waiting.set(e);
                }
            });
            thread.start();
            assertThat(context.reached.await(30, TimeUnit.SECONDS)).as("it waits").isTrue();
            switch (end) {
                case CANCELLED -> cancelled.set(true);
                case STOPPED -> jobs.stop();
                case INTERRUPTED -> thread.interrupt();
                case TIMEOUT -> { }
            }
            thread.join(15_000);
            assertThat(thread.isAlive()).as("still waiting").isFalse();
            assertThat(first.isDone()).isFalse();

            switch (end) {
                case CANCELLED -> assertThat(waiting.get()).isInstanceOfSatisfying(TaskFailure.class,
                        f -> assertThat(f.code()).isEqualTo("CANCELLED"));
                case TIMEOUT -> assertThat(waiting.get()).isInstanceOfSatisfying(TaskFailure.class, f -> {
                    assertThat(f.code()).isEqualTo("OVERWRITE_TIMEOUT");
                    assertThat(f.retryable()).isTrue();
                });
                default -> assertThat(waiting.get()).as("left unanswered, to be delivered again")
                        .isInstanceOf(ReplyNotAcceptedException.class);
            }
            half.go.countDown();
            first.get(60, TimeUnit.SECONDS);
        } finally {
            half.go.countDown();
            pool.shutdownNow();
        }
        assertThat(count(segment)).as("the first job's row alone").isEqualTo(1);
    }

    // ------------------------------------------------------------------ values

    @Test
    void aTimeKeepsItsFractionsAndCanBeBoundAgainAndImportedBack() throws Exception {
        assumeTrue(!DATABASE.equals("oracle"), "Oracle has no TIME");
        var opens = table("opens", "id int, at time(6)");
        var back = table("back", "id int, at time(6)");
        db.update("insert into " + opens + " values (1, '09:30:00.123456')");

        var read = first("select at from " + opens, List.of());
        assertThat(read.failures).isEmpty();
        assertThat(read.out).containsEntry("at", "09:30:00.123456");
        assertThat(first("select count(*) as n from " + opens + " where at = :at", List.of("at:time"),
                new Variable("at", read.out.get("at"))).out).containsEntry("n", "1");

        if (DATABASE.equals("mariadb")) {
            db.update("insert into " + opens + " values (2, '30:15:00'), (3, '-01:00:00.5')");
            assertThat(first("select at from " + opens + " where id = 2", List.of()).out).containsEntry("at", "30:15:00.000000");
        }
        assertThat(run(files(dir, j -> {
            j.setKind(FilesWorkerProperties.Kind.EXTRACT);
            j.setSql("select id, at from " + opens);
            j.setFileName("opens.csv");
        }).registration("j")).failures).isEmpty();
        assertThat(run(importing(back), new Variable("fileName", "opens.csv")).failures).isEmpty();
        assertThat(db.queryForObject("select count(*) from " + opens + " o join " + back + " b on o.id = b.id and o.at = b.at", Integer.class))
                .isEqualTo(count(opens));
    }

    @Test
    void whatAJobReadsCanBeBoundAgain() {
        var types = switch (DATABASE) {
            case "postgres" -> "at timestamptz, plain timestamp, token bytea, doc jsonb, note text";
            case "mariadb" -> "at timestamp null, plain datetime, token blob, doc json, note longtext";
            case "oracle" -> "at timestamp with time zone, plain timestamp, token raw(10), doc json, note clob";
            default -> "at timestamp with time zone, plain timestamp, token varbinary(10), doc json, note clob";
        };
        var paid = table("paid", types);
        var before = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Madrid"));
        try {
            var doc = DATABASE.equals("h2") ? "json '{\"room\":\"101\"}'" : "'{\"room\":\"101\"}'";
            var token = switch (DATABASE) {
                case "postgres" -> "'\\xcafe01'";
                case "oracle" -> "hextoraw('cafe01')";
                default -> "x'cafe01'";
            };
            var at = DATABASE.equals("mariadb") ? "'2026-07-01 10:00:00'" : "timestamp '2026-07-01 10:00:00 +00:00'";
            if (!DATABASE.equals("mariadb")) at = at.replace("timestamp '", DATABASE.equals("oracle") ? "timestamp '" : "timestamp with time zone '");
            db.update("insert into " + paid + " values (" + at + ", timestamp '2026-03-29 02:30:00', " + token + ", " + doc + ", 'late arrival')");

            var read = first("select at, plain, token, doc, note from " + paid, List.of());

            assertThat(read.failures).isEmpty();
            assertThat(read.out).containsEntry("plain", "2026-03-29T02:30").containsEntry("token", "yv4B")
                    .containsEntry("note", "late arrival")
                    .containsEntry("at", DATABASE.equals("mariadb") ? "2026-07-01T10:00" : "2026-07-01T10:00Z");
            assertThat(read.out.get("doc")).isEqualToIgnoringWhitespace("{\"room\":\"101\"}");

            var again = first("select count(*) as n from " + paid + " where at = :at and plain = :plain and token = :token",
                    List.of("at:timestamp", "plain:timestamp", "token:binary"),
                    read.out.entrySet().stream().map(e -> new Variable(e.getKey(), e.getValue())).toArray(Variable[]::new));
            assertThat(again.failures).isEmpty();
            assertThat(again.out).containsEntry("n", "1");
        } finally {
            TimeZone.setDefault(before);
        }
    }

    @Test
    void anExtractWithZonedTimesAndLongTextIsImportedBack() throws Exception {
        var columns = switch (DATABASE) {
            case "postgres" -> "id int, at timestamptz, note text";
            case "mariadb" -> "id int, at timestamp null, note longtext";
            default -> "id int, at timestamp with time zone, note clob";
        };
        var pay = table("pay", columns);
        var back = table("back", columns);
        var zoned = !DATABASE.equals("mariadb");
        Files.writeString(dir.resolve("in.csv"), "id,at,note\n1,2026-07-01T10:00:00" + (zoned ? "+02:00" : "") + ",late arrival\n2,2026-07-01 10:00:00,\n");
        assertThat(run(importing(pay), new Variable("fileName", "in.csv")).failures).isEmpty();

        assertThat(run(files(dir, j -> {
            j.setKind(FilesWorkerProperties.Kind.EXTRACT);
            j.setSql("select id, at, note from " + pay + " order by id");
            j.setFileName("pay.csv");
        }).registration("j")).failures).isEmpty();
        assertThat(Files.readString(dir.resolve("pay.csv"))).contains("late arrival")
                .containsPattern(zoned ? "1,2026-07-01T(10:00\\+02:00|08:00Z),late" : "1,2026-07-01T10:00,late");

        assertThat(run(importing(back), new Variable("fileName", "pay.csv")).failures).isEmpty();
        assertThat(db.queryForObject("select count(*) from " + pay + " p join " + back + " b on p.id = b.id and p.at = b.at", Integer.class))
                .isEqualTo(2);
    }

    private TaskRegistration<?, ?> importing(String table) {
        return files(dir, j -> {
            j.setKind(FilesWorkerProperties.Kind.IMPORT);
            j.setTable(table);
        }).registration("j");
    }

    @Test
    void onPostgresArraysArriveAsLists() {
        assumeTrue(DATABASE.equals("postgres"));
        var booking = table("booking", "tags text[]");

        var read = first("insert into " + booking + " values (array['vip', null]) returning tags, array[array[1,2],array[3,4]] as rooms,"
                + " array[timestamptz '2026-07-01 10:00:00+00'] as times, array['{\"a\": 1}'::jsonb] as docs,"
                + " array['\\xcafe01'::bytea] as tokens, '10.0.0.1'::inet as ip, '<a/>'::xml as doc", List.of());

        assertThat(read.failures).isEmpty();
        assertThat(read.out).containsEntry("tags", "[\"vip\",null]").containsEntry("rooms", "[[1,2],[3,4]]")
                .containsEntry("times", "[\"2026-07-01T10:00Z\"]").containsEntry("docs", "[\"{\\\"a\\\": 1}\"]")
                .containsEntry("tokens", "[\"yv4B\"]").containsEntry("ip", "10.0.0.1").containsEntry("doc", "<a/>");
        assertThat(count(booking)).isEqualTo(1);
    }

    @Test
    void aCursorColumnFailsTheJobWithNothingDone() {
        assumeTrue(DATABASE.equals("oracle") || DATABASE.equals("postgres"));
        var booking = table("booking", "id int");
        if (DATABASE.equals("postgres")) {
            db.execute("create or replace function cursor_" + ID + "() returns refcursor language plpgsql as"
                    + " $$ declare c refcursor; begin open c for select 1; return c; end $$");
        }
        var cursor = DATABASE.equals("oracle") ? "cursor(select 1 from dual)" : "cursor_" + ID + "()";

        var read = first("insert into " + booking + " values (1);\nselect " + cursor + " as c" + FROM_DUAL, List.of());

        assertThat(read.failures).singleElement().asString().contains("UNSUPPORTED_TYPE");
        assertThat(count(booking)).isZero();
    }

    // ------------------------------------------------------------------ memory

    /** The job alone in a JVM: {@code extract|rows|first <url> <user> <password> <sql> <directory>}. */
    public static void main(String[] args) {
        user = new DriverManagerDataSource(args[1], args[2], args[3]);
        var registration = args[0].equals("extract")
                ? files(Path.of(args[5]), j -> {
                    j.setKind(FilesWorkerProperties.Kind.EXTRACT);
                    j.setSql(args[4]);
                    j.setFileName("big.csv");
                    j.setRowCountVariable("n");
                }).registration("j")
                : sql(user, args[4], j -> {
                    j.setResult(SqlWorkerProperties.Result.valueOf(args[0].toUpperCase()));
                    j.setRowCountVariable("n");
                }).registration("j");
        var sink = run(registration);
        System.out.println("ROWS " + sink.out.get("n") + " FAILED " + sink.failures);
    }

    /** 200 documents of a million bytes: too large for the process, and read one after another into the file. */
    @ParameterizedTest
    @CsvSource({"extract, ROWS 200 FAILED []", "first, RESULT_TOO_LARGE", "rows, RESULT_TOO_LARGE"})
    void largeDocumentsAreNotHeldInMemory(String what, String expected) throws Exception {
        assumeTrue(!DATABASE.equals("h2"), "an in-memory database holds its rows itself");
        var document = table("document", "content " + switch (DATABASE) {
            case "postgres" -> "bytea";
            case "mariadb" -> "longblob";
            default -> "blob";
        });
        db.update("insert into " + document + " values (?)", (Object) new byte[1_000_000]);

        assertThat(inASmallHeap(what, "select i, content from " + document + ", " + numbers(200)))
                .contains(expected).doesNotContain("OutOfMemory");
    }

    /** 400,000 rows of 400 characters, several times what the JVM may use. */
    @ParameterizedTest
    @CsvSource({"extract, ROWS 400000 FAILED []", "first, ROWS 400000 FAILED []", "rows, TOO_MANY_ROWS"})
    void aLargeResultIsNotHeldInMemory(String what, String expected) throws Exception {
        assumeTrue(!DATABASE.equals("h2"), "an in-memory database holds its rows itself");
        assertThat(inASmallHeap(what, "select i, rpad('x', 400, 'x') as note from " + numbers(400_000)))
                .contains(expected).doesNotContain("OutOfMemory");
    }

    private String inASmallHeap(String what, String sql) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx64m", "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                DataJobsJpaE2eTest.class.getName(), what, user.getUrl(), USER, PASSWORD,
                sql, dir.toString())
                .redirectErrorStream(true).start();
        return new String(process.getInputStream().readAllBytes());
    }
}
