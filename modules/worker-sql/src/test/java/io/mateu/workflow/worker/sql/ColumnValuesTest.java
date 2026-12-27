package io.mateu.workflow.worker.sql;

import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.Job;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a job hands to the process for each kind of column: whole, or the job fails and commits nothing. */
class ColumnValuesTest {

    DriverManagerDataSource dataSource;
    JdbcTemplate jdbc;

    @BeforeEach
    void database() {
        dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table booking (id int)");
    }

    private Map<String, Object> run(Result result, String sql, Map<String, Object> variables, String... parameters) {
        var job = new Job();
        job.setSql(sql);
        job.setResult(result);
        job.setMaxRows(3);
        job.setParameters(List.of(parameters));
        var properties = new SqlWorkerProperties();
        properties.getJobs().put("j", job);
        return new SqlJobs(properties, () -> dataSource, new DefaultResourceLoader(), null).handler("j").handle(variables, null);
    }

    private Object first(String expression) {
        return run(Result.FIRST, "select " + expression + " as it", Map.of()).get("it");
    }

    @Test
    void binaryIsBase64AndCanBeBoundAgain() {
        assertThat(first("x'cafe01'")).isEqualTo("yv4B");
        assertThat(first("cast(x'cafe01' as blob)")).isEqualTo("yv4B");
        assertThat(run(Result.FIRST, "select 1 as one where x'cafe01' = :token", Map.of("token", "yv4B"), "token:binary"))
                .containsEntry("one", 1);
        assertThatThrownBy(() -> run(Result.FIRST, "select 1 where x'00' = :token", Map.of("token", "no base64!"), "token:binary"))
                .isInstanceOfSatisfying(TaskFailure.class, f -> assertThat(f.code()).isEqualTo("BAD_PARAMETER"));
    }

    @Test
    void jsonLongTextAndArraysArriveAsWhatTheyHold() {
        assertThat(first("json '{\"room\":\"101\"}'")).isEqualTo("{\"room\":\"101\"}");
        assertThat(first("cast('late arrival' as clob)")).isEqualTo("late arrival");
        assertThat(first("array['a', null, 'b']")).isEqualTo(java.util.Arrays.asList("a", null, "b"));
        assertThat(first("array[array[1, 2], array[3, 4]]")).isEqualTo(List.of(List.of(1, 2), List.of(3, 4)));
        assertThat(first("interval '1' day")).isEqualTo("INTERVAL '1' DAY");
        assertThat(first("cast(null as blob)")).isNull();
    }

    @Test
    void aTimeKeepsItsZoneOrItsHourAndCanBeBoundAgain() {
        var before = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Madrid"));
        try {
            assertThat(first("timestamp with time zone '2026-07-01 10:00:00+00'")).isEqualTo("2026-07-01T10:00Z");
            assertThat(first("timestamp '2026-03-29 02:30:00'"))
                    .as("an hour the JVM's own zone skips").isEqualTo("2026-03-29T02:30");
            assertThat(run(Result.FIRST, "select 1 as one where timestamp '2026-03-29 02:30:00' = :at",
                    Map.of("at", "2026-03-29T02:30"), "at:timestamp")).containsEntry("one", 1);
        } finally {
            TimeZone.setDefault(before);
        }
    }

    @Test
    void aColumnThatCannotBeReadFailsTheJobWithNothingDone() {
        for (var result : List.of(Result.FIRST, Result.ROWS)) {
            assertThatThrownBy(() -> run(result, "insert into booking values (1);\nselect row(1, 'a') as pair", Map.of()))
                    .isInstanceOfSatisfying(TaskFailure.class, f -> {
                        assertThat(f.code()).isEqualTo("UNSUPPORTED_TYPE");
                        assertThat(f.retryable()).isFalse();
                        assertThat(f.getMessage()).contains("'pair'");
                    });
        }
        assertThat(jdbc.queryForObject("select count(*) from booking", Integer.class)).isZero();
    }

    @Test
    void asManyRowsAsMaxRowsAreFineAndOneMoreIsNot() {
        assertThat((List<?>) run(Result.ROWS, "select x from system_range(1, 3)", Map.of()).get("rows")).hasSize(3);
        assertThatThrownBy(() -> run(Result.ROWS, "select x from system_range(1, 4)", Map.of()))
                .isInstanceOfSatisfying(TaskFailure.class, f -> assertThat(f.code()).isEqualTo("TOO_MANY_ROWS"));
    }

    /** What came as null from a table of documents: the engine takes a million characters in one variable. */
    @Test
    void aBinaryTooLargeForTheProcessFailsTheJobWithNothingDone() {
        jdbc.execute("create table document (name varchar(20), content blob, inline varbinary(2000000))");
        jdbc.update("insert into document values ('small', ?, ?)", new byte[786_432], new byte[786_432]);
        jdbc.update("insert into document values ('blob', ?, null)", (Object) new byte[786_433]);
        jdbc.update("insert into document values ('inline', null, ?)", (Object) new byte[786_433]);

        assertThat((String) run(Result.FIRST, "select * from document where name = 'small'", Map.of()).get("content")).hasSize(1_048_576);
        for (var name : List.of("blob", "inline")) {
            assertThatThrownBy(() -> run(Result.FIRST, "insert into booking values (1);\nselect * from document where name = '" + name + "'", Map.of()))
                    .isInstanceOfSatisfying(TaskFailure.class, f -> {
                        assertThat(f.code()).isEqualTo("RESULT_TOO_LARGE");
                        assertThat(f.retryable()).isFalse();
                        assertThat(f.getMessage()).contains(name.equals("blob") ? "'content'" : "'inline'");
                    });
        }
        assertThat(jdbc.queryForObject("select count(*) from booking", Integer.class)).isZero();
    }

    @Test
    void rowsThatTogetherAreTooLargeForTheProcessFailTheJob() {
        assertThat((List<?>) run(Result.ROWS, "select repeat('x', 2000000) as note from system_range(1, 3)", Map.of()).get("rows")).hasSize(3);
        assertThatThrownBy(() -> run(Result.ROWS, "select repeat('x', 3000000) as note from system_range(1, 3)", Map.of()))
                .isInstanceOfSatisfying(TaskFailure.class, f -> assertThat(f.code()).isEqualTo("RESULT_TOO_LARGE"));
    }
}
