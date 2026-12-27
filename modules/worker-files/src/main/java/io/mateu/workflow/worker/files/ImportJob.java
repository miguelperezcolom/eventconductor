package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Job;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Mode;
import io.mateu.workflow.worker.sql.OverwriteTarget;
import io.mateu.workflow.worker.sql.ResultReader;
import io.mateu.workflow.worker.sql.SqlJobHandler;
import io.mateu.workflow.worker.sql.SqlParameter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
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
    /** {@code microsoft.sql.Types.DATETIMEOFFSET}. */
    private static final int SQL_SERVER_DATETIMEOFFSET = -155;

    private final String name;
    private final Job job;
    private final FileLocations locations;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final OverwriteTarget overwrites;

    ImportJob(String name, Job job, FileLocations locations, JdbcTemplate jdbc, TransactionTemplate transactions,
              OverwriteTarget overwrites) {
        this.overwrites = overwrites;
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
        var fileName = FileJob.fileName(variables, job.getFileVariable());
        locations.readable(job.getLocation(), fileName); // a bad name fails before a connection is taken
        var charset = Charset.forName(job.getCharset());
        try {
            var output = transactions.execute(status -> {
                try (var raw = open(fileName);
                     var in = fileName.endsWith(".gz") ? new GZIPInputStream(raw) : raw;
                     var text = CsvText.of(in, charset);
                     var csv = new Csv.CsvReader(text, job.getDelimiter())) {
                    try {
                        return load(csv, context);
                    } catch (CharacterCodingException e) {
                        throw new TaskFailure("BAD_FILE", "line " + csv.line() + " of '" + fileName + "' is not "
                                + text.charset() + " text; nothing was imported. If the file is in another encoding,"
                                + " set workflow.files.jobs." + name + ".charset", false);
                    }
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            return output;
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof NoSuchFileException) {
                throw new TaskFailure("FILE_NOT_FOUND", "no file '" + fileName + "' in location '"
                        + job.getLocation() + "'", false);
            }
            if (e.getCause() instanceof IOException io) {
                throw new TaskFailure("BAD_FILE", io.getMessage(), false);
            }
            throw e;
        }
    }

    /** Opens the file; once more when it has just been replaced, as Kubernetes does with a mounted ConfigMap. */
    private InputStream open(String fileName) throws IOException {
        try {
            return Files.newInputStream(locations.readable(job.getLocation(), fileName), LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException replaced) {
            return Files.newInputStream(locations.readable(job.getLocation(), fileName), LinkOption.NOFOLLOW_LINKS);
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
            overwrites.empty(jdbc, job.getTable(), context, OverwriteTarget.DEFAULT_WAIT);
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
                var sqlServer = ResultReader.isSqlServer(rs.getStatement().getConnection().getMetaData().getDatabaseProductName());
                for (int i = 0; i < types.length; i++) {
                    var type = meta.getColumnType(i + 1);
                    types[i] = sqlServer && type == Types.TIME ? Types.VARCHAR // its driver rounds a time to 1/300 s
                            : type != SQL_SERVER_DATETIMEOFFSET && ResultReader.isZoned(type, meta.getColumnTypeName(i + 1))
                            ? Types.TIMESTAMP_WITH_TIMEZONE : type;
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
            // Without an offset, the time is the database session's, as the database itself reads it.
            case Types.TIMESTAMP_WITH_TIMEZONE -> SqlParameter.dateTime(isoDateTime(value));
            case SQL_SERVER_DATETIMEOFFSET -> datetimeoffset(text, value);
            case Types.TIME -> time(text, value);
            default -> text;
        };
    }

    /** {@code 2026-07-01 10:00:00 +02:00} as {@code 2026-07-01T10:00:00+02:00}. */
    private static String isoDateTime(String value) {
        return value.replaceFirst(" ", "T").replace(" ", "");
    }

    /** SQL Server reads more ways to write it than ISO, a date alone for one: those it reads itself. */
    private static Object datetimeoffset(String text, String value) {
        try {
            return SqlParameter.dateTime(isoDateTime(value));
        } catch (DateTimeParseException e) {
            return text;
        }
    }

    /** MariaDB's TIME is also a length, past 24 hours or negative: the database reads that text itself. */
    private static Object time(String text, String value) {
        try {
            return DateTimeFormatter.ISO_TIME.parseBest(value, OffsetTime::from, LocalTime::from);
        } catch (DateTimeParseException e) {
            return text;
        }
    }
}
