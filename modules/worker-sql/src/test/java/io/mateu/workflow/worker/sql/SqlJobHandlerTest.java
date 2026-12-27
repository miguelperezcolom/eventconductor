package io.mateu.workflow.worker.sql;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.Job;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.Result;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.Target;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.TargetMode;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.Verify;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SqlJobHandlerTest {

    DriverManagerDataSource dataSource;
    JdbcTemplate jdbc;
    SqlWorkerProperties properties;
    final List<String> recorded = new ArrayList<>();

    @BeforeEach
    void database() {
        dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table customers (id int primary key, email varchar(100), country varchar(2), spent decimal(10,2), since date)");
        jdbc.execute("create table segment (id int, email varchar(100))");
        jdbc.update("insert into customers values (1, 'a@x.com', 'ES', 500.00, date '2025-01-01')");
        jdbc.update("insert into customers values (2, 'b@x.com', 'ES', 20.00, date '2026-06-01')");
        jdbc.update("insert into customers values (3, 'c@x.com', 'FR', 900.00, date '2024-03-01')");
        properties = new SqlWorkerProperties();
    }

    private SqlJobHandler handler(String name, Job job) {
        properties.getJobs().put(name, job);
        return new SqlJobs(properties, () -> dataSource, new DefaultResourceLoader(),
                (j, outcome, nanos) -> recorded.add(j + ":" + outcome)).handler(name);
    }

    private static Job job(String sql, String... parameters) {
        var job = new Job();
        job.setSql(sql);
        job.setParameters(List.of(parameters));
        return job;
    }

    @Test
    void anInsertSelectOverwritesTheTargetAndReportsTheRowCount() {
        jdbc.update("insert into segment values (99, 'stale@x.com')");
        var job = job("insert into segment select id, email from customers where country = :country", "country");
        var target = new Target();
        target.setTable("segment");
        target.setMode(TargetMode.OVERWRITE);
        job.setTarget(target);
        job.setRowCountVariable("segmentSize");

        var output = handler("build-segment", job).handle(Map.of("country", "ES"), null);

        assertThat(output).containsEntry("segmentSize", 2L);
        assertThat(jdbc.queryForList("select id from segment order by id", Integer.class)).containsExactly(1, 2);
        assertThat(recorded).containsExactly("build-segment:completed");
    }

    @Test
    void appendKeepsWhatTheTargetHad() {
        jdbc.update("insert into segment values (99, 'kept@x.com')");
        var job = job("insert into segment select id, email from customers where country = 'FR'");
        var target = new Target();
        target.setTable("segment");
        job.setTarget(target);

        handler("append", job).handle(Map.of(), null);

        assertThat(jdbc.queryForObject("select count(*) from segment", Integer.class)).isEqualTo(2);
    }

    @Test
    void severalStatementsRunInOneTransactionAndAFailedVerificationRollsThemAllBack() {
        var job = job("""
                delete from segment;
                insert into segment select id, email from customers where spent > :minimum
                """, "minimum:number");
        var verify = new Verify();
        verify.setMinRows(5L);
        job.setVerify(verify);
        jdbc.update("insert into segment values (99, 'kept@x.com')");

        assertThatThrownBy(() -> handler("vip", job).handle(Map.of("minimum", "100"), null))
                .isInstanceOfSatisfying(TaskFailure.class, failure -> {
                    assertThat(failure.code()).isEqualTo("VERIFICATION_FAILED");
                    assertThat(failure.retryable()).isFalse();
                    assertThat(failure.getMessage()).contains("2 rows, fewer than minRows (5)");
                });
        assertThat(jdbc.queryForList("select id from segment", Integer.class))
                .as("the delete was rolled back too").containsExactly(99);
        assertThat(recorded).containsExactly("vip:verification_failed");
    }

    @Test
    void maxRowsVerificationFailsTooMany() {
        var job = job("select id from customers");
        job.setResult(Result.ROWS);
        var verify = new Verify();
        verify.setMaxRows(2L);
        job.setVerify(verify);

        assertThatThrownBy(() -> handler("too-many", job).handle(Map.of(), null))
                .hasMessageContaining("3 rows, more than maxRows (2)");
    }

    @Test
    void firstPutsTheColumnsOfTheFirstRowInTheProcess() {
        var job = job("select count(*) as pending, max(since) as newest from customers where since >= :from", "from:date");
        job.setResult(Result.FIRST);

        var output = handler("count", job).handle(Map.of("from", "2025-01-01"), null);

        assertThat(output).containsEntry("pending", 2L).containsEntry("newest", "2026-06-01");
    }

    @Test
    void rowsComeBackAsAListCappedByMaxRows() {
        var job = job("select id, email from customers where country = :country order by id", "country");
        job.setResult(Result.ROWS);
        job.setResultVariable("customers");
        job.setRowCountVariable("n");

        var output = handler("list", job).handle(Map.of("country", "ES"), null);

        assertThat(output.get("customers")).isEqualTo(List.of(
                Map.of("id", 1, "email", "a@x.com"), Map.of("id", 2, "email", "b@x.com")));
        assertThat(output).containsEntry("n", 2L);

        job.setMaxRows(1);
        assertThatThrownBy(() -> handler("list-capped", job).handle(Map.of("country", "ES"), null))
                .isInstanceOfSatisfying(TaskFailure.class, failure -> assertThat(failure.code()).isEqualTo("TOO_MANY_ROWS"));
    }

    @Test
    void aMissingOrMalformedParameterIsNotRetryable() {
        var job = job("select * from customers where id = :id", "id:integer");
        job.setResult(Result.ROWS);
        var handler = handler("by-id", job);

        assertThatThrownBy(() -> handler.handle(Map.of(), null))
                .isInstanceOfSatisfying(TaskFailure.class, failure -> {
                    assertThat(failure.code()).isEqualTo("MISSING_PARAMETER");
                    assertThat(failure.retryable()).isFalse();
                });
        assertThatThrownBy(() -> handler.handle(Map.of("id", "1; drop table customers"), null))
                .isInstanceOfSatisfying(TaskFailure.class, failure -> assertThat(failure.code()).isEqualTo("BAD_PARAMETER"));
        assertThat(jdbc.queryForObject("select count(*) from customers", Integer.class)).isEqualTo(3);
    }

    @Test
    void aStringParameterIsBoundNeverInterpolated() {
        var job = job("select count(*) as n from customers where email = :email", "email");
        job.setResult(Result.FIRST);

        var output = handler("by-email", job).handle(Map.of("email", "x' or '1'='1"), null);

        assertThat(output).containsEntry("n", 0L);
    }

    @Test
    void parameterTypesConvert() {
        var job = job("select count(*) as n from customers where (:vip = true and spent > :spent) or since > cast(:at as timestamp)",
                "vip:boolean", "spent:number", "at:timestamp");
        job.setResult(Result.FIRST);

        var output = handler("types", job).handle(Map.of("vip", "true", "spent", "400", "at", "2030-01-01T00:00:00Z"), null);

        assertThat(output).containsEntry("n", 2L);
        assertThatThrownBy(() -> handler("types-bad", job).handle(Map.of("vip", "maybe", "spent", "1", "at", "2030-01-01T00:00:00Z"), null))
                .hasMessageContaining("is not a boolean");
    }

    @Test
    void aCancelledTaskStopsBeforeTheNextStatementAndRollsBack() {
        var job = job("""
                delete from customers;
                select 1
                """);
        var context = new TaskContext() {
            int asked;
            public String taskExecutionId() { return "t"; }
            public String processId() { return "p"; }
            public String workflowDefinitionId() { return "d"; }
            public String stepId() { return "s"; }
            public boolean isCancelled() { return ++asked > 1; }
            public void progress(String message) { }
        };

        assertThatThrownBy(() -> handler("cancel", job).handle(Map.of(), context))
                .isInstanceOfSatisfying(TaskFailure.class, failure -> assertThat(failure.code()).isEqualTo("CANCELLED"));
        assertThat(jdbc.queryForObject("select count(*) from customers", Integer.class)).isEqualTo(3);
    }

    @Test
    void aDatabaseErrorIsRetryable() {
        var job = job("insert into nowhere values (1)");

        assertThatThrownBy(() -> handler("broken", job).handle(Map.of(), null))
                .isNotInstanceOf(TaskFailure.class);
        assertThat(recorded).containsExactly("broken:error");
    }

    @Test
    void statementsSplitOnASemicolonThatEndsALine() {
        assertThat(SqlJobHandler.split("a;\nb ;  \r\n  c; d\n;")).containsExactly("a", "b", "c; d");
        assertThat(SqlJobHandler.split(null)).isEmpty();
    }

    @Test
    void jdbcValuesArePlain() {
        assertThat(SqlJobHandler.plain(java.sql.Timestamp.valueOf("2026-01-02 03:04:05"))).isEqualTo("2026-01-02T03:04:05");
        assertThat(SqlJobHandler.plain(java.sql.Time.valueOf("03:04:05"))).isEqualTo("03:04:05");
        assertThat(SqlJobHandler.plain(java.time.LocalDate.of(2026, 1, 2))).isEqualTo("2026-01-02");
        assertThat(SqlJobHandler.plain(UUID.fromString("00000000-0000-0000-0000-000000000001")))
                .isEqualTo("00000000-0000-0000-0000-000000000001");
        assertThat(SqlJobHandler.plain(new byte[]{1})).as("base64").isEqualTo("AQ==");
        assertThat(SqlJobHandler.plain(7)).isEqualTo(7);
    }

    @Test
    void misconfigurationStopsTheStartup() {
        assertThatThrownBy(() -> handler("Bad_Name", job("select 1")))
                .hasMessageContaining("lower case letters");
        properties.getJobs().clear();

        var noSql = new Job();
        assertThatThrownBy(() -> handler("no-sql", noSql)).hasMessageContaining("exactly one of 'sql' and 'file'");
        properties.getJobs().clear();

        var unknown = job("select 1");
        unknown.setDatasource("crm");
        assertThatThrownBy(() -> handler("unknown-ds", unknown)).hasMessageContaining("datasource 'crm'");
        properties.getJobs().clear();

        var injection = job("insert into segment select 1, 'x'");
        var target = new Target();
        target.setTable("segment; drop table customers");
        injection.setTarget(target);
        assertThatThrownBy(() -> handler("bad-table", injection)).hasMessageContaining("must be a table name");
        properties.getJobs().clear();

        assertThatThrownBy(() -> handler("bad-param", job("select 1", "x:money"))).hasMessageContaining("has type 'money'");
        properties.getJobs().clear();
        assertThatThrownBy(() -> handler("bad-param-name", job("select 1", "1x"))).hasMessageContaining("not a parameter name");
        properties.getJobs().clear();

        var missingFile = new Job();
        missingFile.setFile("classpath:sql/nope.sql");
        assertThatThrownBy(() -> handler("missing-file", missingFile)).hasMessageContaining("cannot read");
    }

    @Test
    void aJobCanReadItsSqlFromAFileAndUseANamedDatasource() {
        var named = new SqlWorkerProperties.Datasource();
        named.setUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        named.setUsername("sa");
        named.setDriverClassName("org.h2.Driver");
        properties.getDatasources().put("other", named);
        var job = new Job();
        job.setFile("classpath:sql/one-row.sql");
        job.setDatasource("other");
        job.setResult(Result.FIRST);

        var output = handler("from-file", job).handle(Map.of(), null);

        assertThat(output).containsEntry("answer", 42);
        var registration = new SqlJobs(properties, () -> dataSource, new DefaultResourceLoader(), null).registration("from-file");
        assertThat(registration.ref()).isEqualTo("sql-from-file@1");
        assertThat(registration.topic()).isEqualTo("sql-jobs");
    }

    /** SQL Server applies that limit to what a procedure writes too: it would stop halfway, and commit. */
    @Test
    void theRowLimitIsNotGivenToSqlServer() {
        assertThat(rowLimitGivenTo("Microsoft SQL Server")).isEmpty();
        assertThat(rowLimitGivenTo("PostgreSQL")).containsExactly(3);
    }

    private List<Integer> rowLimitGivenTo(String product) {
        var limits = new java.util.ArrayList<Integer>();
        var database = new org.springframework.jdbc.datasource.DelegatingDataSource(jdbc.getDataSource()) {
            @Override
            public java.sql.Connection getConnection() throws java.sql.SQLException {
                return spied(java.sql.Connection.class, super.getConnection(), product, limits);
            }
        };
        var job = job("select id from customers where id < 3 order by id");
        job.setResult(Result.ROWS);
        job.setMaxRows(2);
        new SqlJobHandler("limited", job, job.getSql(), new org.springframework.jdbc.core.JdbcTemplate(database),
                new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(database)), null)
                .handle(Map.of(), null);
        return limits;
    }

    private static <T> T spied(Class<T> type, T target, String product, List<Integer> limits) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getName().equals("getDatabaseProductName")) {
                return product;
            }
            if (method.getName().equals("setMaxRows")) {
                limits.add((Integer) args[0]);
            }
            Object answer;
            try {
                answer = method.invoke(target, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
            if (answer instanceof java.sql.DatabaseMetaData data) {
                return spied(java.sql.DatabaseMetaData.class, data, product, limits);
            }
            if (answer instanceof java.sql.PreparedStatement statement) {
                return spied(java.sql.PreparedStatement.class, statement, product, limits);
            }
            return answer;
        }));
    }

    @Test
    void aTimestampTakesAnOffsetOfHoursOnly() {
        var parameter = SqlParameter.parse("j", "at:timestamp");
        assertThat(parameter.convert("2026-07-01T10:00:00+02")).isEqualTo(java.time.OffsetDateTime.parse("2026-07-01T10:00:00+02:00"));
        assertThat(parameter.convert("2026-07-01T10:00:00+02:00")).isEqualTo(java.time.OffsetDateTime.parse("2026-07-01T10:00:00+02:00"));
        assertThat(parameter.convert("2026-07-01T10:00")).isEqualTo(java.time.LocalDateTime.parse("2026-07-01T10:00"));
    }
}
