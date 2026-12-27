package io.mateu.workflow.worker.sql;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.Job;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.Result;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.TargetMode;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Runs one configured SQL job: binds its parameters from the process variables, runs its statements in
 * one transaction, checks {@code verify}, and answers the row count and (optionally) the result.
 *
 * <p>Failures a retry cannot fix — a missing or malformed parameter, a failed verification, a result
 * larger than {@code maxRows} — are non-retryable; a database error is an ordinary exception, so the
 * step's {@code retries} apply.
 */
public class SqlJobHandler implements TaskHandler<Map<String, Object>, Map<String, Object>> {

    /** A {@code ;} that ends a line ends a statement. */
    private static final Pattern STATEMENT_END = Pattern.compile(";[ \\t]*(\\r?\\n|$)");
    /** A table name: identifiers, optionally schema-qualified. Never a fragment of SQL. */
    public static final Pattern TABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?");

    private final String name;
    private final Job job;
    private final List<String> statements;
    private final List<SqlParameter> parameters;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final TransactionTemplate transactions;
    private final SqlJobMetrics metrics;
    private final OverwriteTarget overwrites;

    public SqlJobHandler(String name, Job job, String sql, JdbcTemplate jdbc, TransactionTemplate transactions,
                         SqlJobMetrics metrics) {
        this(name, job, sql, jdbc, transactions, metrics, new OverwriteTarget());
    }

    SqlJobHandler(String name, Job job, String sql, JdbcTemplate jdbc, TransactionTemplate transactions,
                  SqlJobMetrics metrics, OverwriteTarget overwrites) {
        this.overwrites = overwrites;
        this.name = name;
        this.job = job;
        this.statements = split(sql);
        if (statements.isEmpty()) {
            throw new IllegalArgumentException("workflow.sql.jobs." + name + " has no SQL");
        }
        if (job.getTarget() != null && (job.getTarget().getTable() == null
                || !TABLE.matcher(job.getTarget().getTable()).matches())) {
            throw new IllegalArgumentException("workflow.sql.jobs." + name + ".target.table must be a table name, was '"
                    + job.getTarget().getTable() + "'");
        }
        this.parameters = SqlParameter.parseAll("workflow.sql.jobs." + name, job.getParameters());
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.transactions = transactions;
        this.metrics = metrics == null ? SqlJobMetrics.NONE : metrics;
    }

    @Override
    public Map<String, Object> handle(Map<String, Object> variables, TaskContext context) {
        var started = System.nanoTime();
        var outcome = "error";
        try {
            var bound = bind(variables == null ? Map.of() : variables);
            var output = transactions.execute(status -> run(bound, context));
            outcome = "completed";
            return output;
        } catch (TaskFailure failure) {
            outcome = failure.code().toLowerCase(Locale.ROOT);
            throw failure;
        } finally {
            metrics.record(name, outcome, System.nanoTime() - started);
        }
    }

    private Map<String, Object> run(MapSqlParameterSource bound, TaskContext context) {
        if (job.getTarget() != null && job.getTarget().getMode() == TargetMode.OVERWRITE) {
            var limit = job.getQueryTimeout();
            overwrites.empty(jdbc, job.getTarget().getTable(), context,
                    limit == null || limit.isZero() ? OverwriteTarget.DEFAULT_WAIT : limit);
        }
        var output = new LinkedHashMap<String, Object>();
        long rowCount = 0;
        for (int i = 0; i < statements.size(); i++) {
            if (context != null && context.isCancelled()) {
                throw new TaskFailure("CANCELLED", "the job was cancelled before statement " + (i + 1), false);
            }
            var statement = statements.get(i);
            var last = i == statements.size() - 1;
            if (last && job.getResult() != Result.NONE) {
                rowCount = query(statement, bound, output);
            } else {
                rowCount = named.update(statement, bound);
            }
        }
        verify(rowCount);
        if (job.getRowCountVariable() != null) {
            output.put(job.getRowCountVariable(), rowCount);
        }
        return output;
    }

    /** Runs the query whose rows go to the process, reading no more of them than it needs; answers how many. */
    private long query(String statement, MapSqlParameterSource bound, Map<String, Object> output) {
        var streaming = ResultReader.streaming(jdbc);
        if (job.getResult() == Result.ROWS && job.getMaxRows() < Integer.MAX_VALUE && !limitsWhatIsWritten()) {
            streaming.setMaxRows(Math.max(0, job.getMaxRows()) + 1);
        }
        var list = new ArrayList<Map<String, Object>>();
        long count = new NamedParameterJdbcTemplate(streaming).query(statement, bound, (ResultSet rs) -> {
            var reader = ResultReader.forTheProcess(rs);
            long n = 0;
            while (reader.next()) {
                n++;
                if (job.getResult() == Result.ROWS && n > job.getMaxRows()) {
                    throw new TaskFailure("TOO_MANY_ROWS", "the query returned more than maxRows (" + job.getMaxRows()
                            + ") rows: write large results to a table, not to the process", false);
                }
                if (job.getResult() == Result.ROWS || n == 1) {
                    list.add(row(reader));
                }
            }
            return n;
        });
        if (job.getResult() == Result.ROWS) {
            output.put(job.getResultVariable(), list);
        } else if (!list.isEmpty()) {
            output.putAll(list.get(0));
        }
        return count;
    }

    /** SQL Server applies a statement's row limit to the inserts, updates and deletes of a procedure it runs too. */
    private boolean limitsWhatIsWritten() {
        return ResultReader.isSqlServer(jdbc.execute((ConnectionCallback<String>) con -> con.getMetaData().getDatabaseProductName()));
    }

    private static Map<String, Object> row(ResultReader reader) throws SQLException {
        var row = new LinkedHashMap<String, Object>();
        for (int i = 1; i <= reader.labels().size(); i++) {
            var label = reader.labels().get(i - 1);
            if (!row.containsKey(label)) { // of two columns with one name, the first
                row.put(label, reader.value(i));
            }
        }
        return row;
    }

    private void verify(long rowCount) {
        var verify = job.getVerify();
        if (verify == null) {
            return;
        }
        if (verify.getMinRows() != null && rowCount < verify.getMinRows()) {
            throw new TaskFailure("VERIFICATION_FAILED", rowCount + " rows, fewer than minRows (" + verify.getMinRows()
                    + "); nothing was committed", false);
        }
        if (verify.getMaxRows() != null && rowCount > verify.getMaxRows()) {
            throw new TaskFailure("VERIFICATION_FAILED", rowCount + " rows, more than maxRows (" + verify.getMaxRows()
                    + "); nothing was committed", false);
        }
    }

    private MapSqlParameterSource bind(Map<String, Object> variables) {
        return SqlParameter.bind(parameters, variables);
    }

    /** A JDBC value as something the worker's JSON writes plainly. */
    public static Object plain(Object value) {
        try {
            return ResultReader.plain(value);
        } catch (SQLException e) {
            throw new IllegalArgumentException("the value could not be read", e);
        }
    }

    /** The statements of a script: a {@code ;} that ends a line ends one. */
    public static List<String> split(String sql) {
        var statements = new ArrayList<String>();
        if (sql == null) {
            return statements;
        }
        for (var part : STATEMENT_END.split(sql)) {
            if (!part.isBlank()) {
                statements.add(part.strip());
            }
        }
        return statements;
    }
}
