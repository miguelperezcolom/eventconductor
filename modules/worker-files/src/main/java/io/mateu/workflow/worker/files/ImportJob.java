package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Job;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Mode;
import io.mateu.workflow.worker.sql.SqlJobHandler;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Import: a CSV file from a location into a table, in one transaction — all of it or none. Each value is
 * converted to its column's type (read from the table), an empty field is NULL. Rows whose shape or values
 * are wrong are skipped up to {@code maxErrors}; one more fails the import ({@code BAD_ROWS}). A file ending
 * in {@code .gz} is read through gunzip.
 */
final class ImportJob implements FileJob {

    private static final Pattern COLUMN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final int PROGRESS_EVERY_BATCHES = 50;

    private final String name;
    private final Job job;
    private final FileLocations locations;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    ImportJob(String name, Job job, FileLocations locations, JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.name = name;
        this.job = job;
        this.locations = locations;
        this.jdbc = jdbc;
        this.transactions = transactions;
        var owner = "workflow.files.jobs." + name;
        if (job.getTable() == null || !SqlJobHandler.TABLE.matcher(job.getTable()).matches()) {
            throw new IllegalArgumentException(owner + ".table must be a table name, was '" + job.getTable() + "'");
        }
        job.getColumns().forEach((header, column) -> {
            if (column == null || !COLUMN.matcher(column).matches()) {
                throw new IllegalArgumentException(owner + ".columns." + header + " must be a column name, was '" + column + "'");
            }
        });
        if (!job.isHeader() && job.getColumns().isEmpty()) {
            throw new IllegalArgumentException(owner + ": a file without a header needs 'columns' (1, 2, … → column)");
        }
        if (job.getBatchSize() < 1) {
            throw new IllegalArgumentException(owner + ".batchSize must be at least 1");
        }
    }

    @Override
    public Map<String, Object> run(Map<String, Object> variables, TaskContext context) {
        var file = locations.resolve(job.getLocation(), FileJob.fileName(variables, job.getFileVariable()));
        var charset = Charset.forName(job.getCharset());
        try {
            var output = transactions.execute(status -> {
                try (var raw = Files.newInputStream(file);
                     var in = file.getFileName().toString().endsWith(".gz") ? new GZIPInputStream(raw) : raw;
                     var csv = new Csv.CsvReader(new InputStreamReader(in, charset), job.getDelimiter())) {
                    return load(csv, context);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            return output;
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof NoSuchFileException) {
                throw new TaskFailure("FILE_NOT_FOUND", "no file '" + file.getFileName() + "' in location '"
                        + job.getLocation() + "'", false);
            }
            if (e.getCause() instanceof IOException io) {
                throw new TaskFailure("BAD_FILE", io.getMessage(), false);
            }
            throw e;
        }
    }

    private Map<String, Object> load(Csv.CsvReader csv, TaskContext context) throws IOException {
        List<String> columns;
        if (job.isHeader()) {
            var header = csv.next();
            if (header == null) {
                columns = List.of();
            } else {
                columns = new ArrayList<>();
                for (var title : header) {
                    var trimmed = title.strip();
                    var column = job.getColumns().getOrDefault(trimmed, trimmed);
                    if (!COLUMN.matcher(column).matches()) {
                        throw new TaskFailure("BAD_FILE", "header '" + trimmed + "' is not a column name;"
                                + " map it under workflow.files.jobs." + name + ".columns", false);
                    }
                    columns.add(column);
                }
            }
        } else {
            columns = new ArrayList<>(job.getColumns().values());
        }
        if (job.getMode() == Mode.OVERWRITE) {
            jdbc.update("delete from " + job.getTable());
        }
        long rows = 0;
        if (!columns.isEmpty()) {
            var types = columnTypes(columns);
            var insert = "insert into " + job.getTable() + " (" + String.join(", ", columns) + ") values ("
                    + String.join(", ", columns.stream().map(c -> "?").toList()) + ")";
            var batch = new ArrayList<Object[]>(job.getBatchSize());
            var errors = new ArrayList<String>();
            int batches = 0;
            List<String> record;
            while (true) {
                var line = csv.line();
                record = csv.next();
                if (record == null) break;
                try {
                    batch.add(convert(record, columns, types));
                } catch (IllegalArgumentException bad) {
                    errors.add("line " + line + ": " + bad.getMessage());
                    if (errors.size() > job.getMaxErrors()) {
                        throw new TaskFailure("BAD_ROWS", errors.size() + " bad row(s), more than maxErrors ("
                                + job.getMaxErrors() + "); nothing was imported. First: " + errors.get(0), false);
                    }
                    continue;
                }
                if (batch.size() == job.getBatchSize()) {
                    rows += flush(insert, batch);
                    if (context != null) {
                        if (context.isCancelled()) {
                            throw new TaskFailure("CANCELLED", "the import was cancelled after " + rows + " rows", false);
                        }
                        if (++batches % PROGRESS_EVERY_BATCHES == 0) {
                            context.progress(rows + " rows imported");
                        }
                    }
                }
            }
            rows += flush(insert, batch);
        }
        FileJob.verify(rows, job, "imported");
        var output = new LinkedHashMap<String, Object>();
        if (job.getRowCountVariable() != null) {
            output.put(job.getRowCountVariable(), rows);
        }
        return output;
    }

    private long flush(String insert, List<Object[]> batch) {
        if (batch.isEmpty()) return 0;
        jdbc.batchUpdate(insert, batch);
        var n = batch.size();
        batch.clear();
        return n;
    }

    /** The SQL type of each column, from the table itself; an unknown column fails here. */
    private int[] columnTypes(List<String> columns) {
        try {
            return jdbc.query("select " + String.join(", ", columns) + " from " + job.getTable() + " where 1 = 0", rs -> {
                var meta = rs.getMetaData();
                var types = new int[columns.size()];
                for (int i = 0; i < types.length; i++) {
                    types[i] = meta.getColumnType(i + 1);
                }
                return types;
            });
        } catch (org.springframework.dao.DataAccessException e) {
            throw new TaskFailure("BAD_FILE", "the columns " + columns + " do not all exist in " + job.getTable()
                    + ": " + e.getMostSpecificCause().getMessage(), false);
        }
    }

    private static Object[] convert(List<String> record, List<String> columns, int[] types) {
        if (record.size() != columns.size()) {
            throw new IllegalArgumentException(record.size() + " fields, expected " + columns.size());
        }
        var values = new Object[record.size()];
        for (int i = 0; i < values.length; i++) {
            var text = record.get(i);
            try {
                values[i] = typed(text, types[i]);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("'" + text + "' is not a valid " + columns.get(i));
            }
        }
        return values;
    }

    static Object typed(String text, int sqlType) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        var value = text.strip();
        return switch (sqlType) {
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> Long.valueOf(value);
            case Types.NUMERIC, Types.DECIMAL, Types.FLOAT, Types.REAL, Types.DOUBLE -> new BigDecimal(value);
            case Types.BOOLEAN, Types.BIT -> switch (value.toLowerCase(Locale.ROOT)) {
                case "true", "1", "yes", "y" -> true;
                case "false", "0", "no", "n" -> false;
                default -> throw new IllegalArgumentException(value);
            };
            case Types.DATE -> LocalDate.parse(value);
            case Types.TIMESTAMP -> LocalDateTime.parse(value.replace(' ', 'T'));
            case Types.TIMESTAMP_WITH_TIMEZONE -> OffsetDateTime.parse(value.replace(' ', 'T'));
            default -> text;
        };
    }
}
