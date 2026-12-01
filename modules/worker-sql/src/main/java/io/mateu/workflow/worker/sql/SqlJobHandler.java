package io.mateu.workflow.worker.sql;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.Job;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.Result;
import io.mateu.workflow.worker.sql.SqlWorkerProperties.TargetMode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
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
    static final Pattern TABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?");

    private final String name;
    private final Job job;
    private final List<String> statements;
    private final List<Parameter> parameters;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final TransactionTemplate transactions;
    private final SqlJobMetrics metrics;

    public SqlJobHandler(String name, Job job, String sql, JdbcTemplate jdbc, TransactionTemplate transactions,
                         SqlJobMetrics metrics) {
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
        this.parameters = job.getParameters().stream().map(spec -> Parameter.parse(name, spec)).toList();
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
            jdbc.update("delete from " + job.getTarget().getTable());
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
                var rows = named.queryForList(statement, bound);
                rowCount = rows.size();
                result(rows, output);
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

    private void result(List<Map<String, Object>> rows, Map<String, Object> output) {
        if (job.getResult() == Result.FIRST) {
            if (!rows.isEmpty()) {
                rows.get(0).forEach((column, value) -> output.put(column.toLowerCase(Locale.ROOT), plain(value)));
            }
            return;
        }
        if (rows.size() > job.getMaxRows()) {
            throw new TaskFailure("TOO_MANY_ROWS", "the query returned " + rows.size() + " rows, more than maxRows ("
                    + job.getMaxRows() + "): write large results to a table, not to the process", false);
        }
        var list = new ArrayList<Map<String, Object>>(rows.size());
        for (var row : rows) {
            var copy = new LinkedHashMap<String, Object>();
            row.forEach((column, value) -> copy.put(column.toLowerCase(Locale.ROOT), plain(value)));
            list.add(copy);
        }
        output.put(job.getResultVariable(), list);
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
        var source = new MapSqlParameterSource();
        for (var parameter : parameters) {
            if (!variables.containsKey(parameter.name())) {
                throw new TaskFailure("MISSING_PARAMETER", "the process has no variable '" + parameter.name()
                        + "' for parameter :" + parameter.name(), false);
            }
            source.addValue(parameter.name(), parameter.convert(variables.get(parameter.name())));
        }
        return source;
    }

    /** A JDBC value as something the worker's JSON writes plainly. */
    static Object plain(Object value) {
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toLocalDateTime().toString();
        if (value instanceof java.sql.Date date) return date.toLocalDate().toString();
        if (value instanceof java.sql.Time time) return time.toLocalTime().toString();
        if (value instanceof java.time.temporal.TemporalAccessor temporal) return temporal.toString();
        if (value instanceof java.util.UUID uuid) return uuid.toString();
        if (value instanceof byte[]) return null;
        return value;
    }

    static List<String> split(String sql) {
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

    /** A parameter and the type its variable is converted to before binding. */
    record Parameter(String name, String type) {

        private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

        static Parameter parse(String job, String spec) {
            var colon = spec.indexOf(':');
            var name = (colon < 0 ? spec : spec.substring(0, colon)).trim();
            var type = colon < 0 ? "string" : spec.substring(colon + 1).trim().toLowerCase(Locale.ROOT);
            if (!NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("workflow.sql.jobs." + job + ": '" + spec + "' is not a parameter name");
            }
            if (!List.of("string", "integer", "number", "boolean", "date", "timestamp").contains(type)) {
                throw new IllegalArgumentException("workflow.sql.jobs." + job + ": parameter " + name + " has type '" + type
                        + "'; use string, integer, number, boolean, date or timestamp");
            }
            return new Parameter(name, type);
        }

        Object convert(Object value) {
            if (value == null) {
                return null;
            }
            var text = String.valueOf(value).trim();
            try {
                return switch (type) {
                    case "integer" -> Long.valueOf(text);
                    case "number" -> new BigDecimal(text);
                    case "boolean" -> {
                        if (!text.equalsIgnoreCase("true") && !text.equalsIgnoreCase("false")) {
                            throw new IllegalArgumentException();
                        }
                        yield Boolean.valueOf(text);
                    }
                    case "date" -> LocalDate.parse(text);
                    case "timestamp" -> OffsetDateTime.parse(text);
                    default -> String.valueOf(value);
                };
            } catch (IllegalArgumentException | DateTimeParseException e) {
                throw new TaskFailure("BAD_PARAMETER", "variable '" + name + "' is not a " + type + ": '" + text + "'", false);
            }
        }
    }
}
