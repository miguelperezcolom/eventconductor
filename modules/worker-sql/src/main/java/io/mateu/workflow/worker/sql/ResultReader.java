package io.mateu.workflow.worker.sql;

import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.worker.api.TaskFailure;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads the rows of a query as values a process variable or a file can hold, on every database: text,
 * numbers, booleans and lists of them. Binary is base64, JSON its text, a time with its zone keeps it.
 *
 * <p>Everything is read here, while the connection is open and the job's transaction can still be rolled
 * back: a column that cannot be translated fails the job with {@code UNSUPPORTED_TYPE} and nothing done.
 */
public final class ResultReader {

    private static final int MOST_ROWS_AT_ONCE = 1000;
    /** What a block of rows may take, going by the largest row so far. */
    private static final long BLOCK = 4 * 1024 * 1024;
    /** Oracle's TIMESTAMP WITH [LOCAL] TIME ZONE and SQL Server's datetimeoffset, beside the standard one. */
    private static final Set<Integer> ZONED = Set.of(Types.TIMESTAMP_WITH_TIMEZONE, -101, -102, -155);

    private final ResultSet rows;
    private final boolean forTheProcess;
    private long total;
    private long rowSize;
    private long largestRow = 1;
    private int read;
    /** How many rows the driver is asked for at a time; 0 for one whose size is not to be touched. */
    private int fetchSize;
    private final List<String> labels = new ArrayList<>();
    private final List<Integer> types = new ArrayList<>();
    private final List<String> typeNames = new ArrayList<>();

    public ResultReader(ResultSet rows) throws SQLException {
        this(rows, false);
    }

    private ResultReader(ResultSet rows, boolean forTheProcess) throws SQLException {
        this.rows = rows;
        this.forTheProcess = forTheProcess;
        // Only where the database keeps the rest of the rows: MariaDB's driver reads them as they come, and
        // loses rows when the size changes on the way.
        var driver = String.valueOf(rows.getStatement().getConnection().getMetaData().getDriverName());
        this.fetchSize = driver.startsWith("PostgreSQL") || driver.startsWith("Oracle") ? rows.getFetchSize() : 0;
        var meta = rows.getMetaData();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            labels.add(meta.getColumnLabel(i).toLowerCase(Locale.ROOT));
            types.add(meta.getColumnType(i));
            typeNames.add(String.valueOf(meta.getColumnTypeName(i)).toLowerCase(Locale.ROOT));
        }
    }

    /**
     * Reads values that become process variables, which have a limit: over it, the job fails with
     * {@code RESULT_TOO_LARGE} before it commits. A binary value takes what the engine takes in one variable
     * ({@link InputLimits#MAX_VALUE_LENGTH}, as base64), and all of them together
     * {@link InputLimits#MAX_TOTAL_LENGTH}.
     */
    public static ResultReader forTheProcess(ResultSet rows) throws SQLException {
        return new ResultReader(rows, true);
    }

    /**
     * The next row. The driver is asked for few at first, and for more at a time while they turn out small:
     * a thousand rows with a document in each would not fit in memory.
     */
    public boolean next() throws SQLException {
        largestRow = Math.max(largestRow, rowSize);
        rowSize = 0;
        if (read > 0 && fetchSize > 0) {
            var size = (int) Math.max(1, Math.min(Math.min(MOST_ROWS_AT_ONCE, 2L * read), BLOCK / largestRow));
            if (size < fetchSize || size >= 2 * fetchSize || size == MOST_ROWS_AT_ONCE && size != fetchSize) {
                rows.setFetchSize(size);
                fetchSize = size;
            }
        }
        if (!rows.next()) {
            return false;
        }
        read = Math.min(read + 1, MOST_ROWS_AT_ONCE);
        return true;
    }

    /**
     * A template that reads a result a block at a time instead of all of it into memory. PostgreSQL only
     * does so inside a transaction.
     */
    public static JdbcTemplate streaming(JdbcTemplate jdbc) {
        var streaming = new JdbcTemplate(jdbc.getDataSource());
        streaming.setQueryTimeout(jdbc.getQueryTimeout());
        var driver = jdbc.execute((ConnectionCallback<String>) con -> con.getMetaData().getDriverName());
        // MySQL's own driver ignores any other size; MariaDB's takes an ordinary one.
        streaming.setFetchSize(String.valueOf(driver).startsWith("MySQL") ? Integer.MIN_VALUE : 1);
        return streaming;
    }

    /** Whether a column of this type holds a point in time with its zone; PostgreSQL's driver says TIMESTAMP. */
    public static boolean isZoned(int type, String typeName) {
        return ZONED.contains(type) || "timestamptz".equalsIgnoreCase(typeName);
    }

    /** By the product name its driver answers. */
    public static boolean isSqlServer(String product) {
        return "Microsoft SQL Server".equalsIgnoreCase(product);
    }

    /** The column labels, lower case. */
    public List<String> labels() {
        return labels;
    }

    /** The current row's value in a column (1-based), as something JSON writes plainly. */
    public Object value(int column) throws SQLException {
        var value = read(column);
        var size = value == null ? 0 : value instanceof String text ? text.length() : String.valueOf(value).length();
        rowSize += size;
        total += size + labels.get(column - 1).length();
        if (forTheProcess && total > InputLimits.MAX_TOTAL_LENGTH) {
            throw tooLarge(column, "takes the result over " + InputLimits.MAX_TOTAL_LENGTH + " characters");
        }
        return value;
    }

    private Object read(int column) throws SQLException {
        var type = types.get(column - 1);
        var typeName = typeNames.get(column - 1);
        try {
            if (isZoned(type, typeName)) {
                return plain(rows.getObject(column, OffsetDateTime.class));
            }
            if ("timetz".equals(typeName)) {
                return plain(rows.getObject(column, OffsetTime.class));
            }
            if ("json".equals(typeName)) {
                return rows.getString(column); // H2 answers bytes and Oracle refuses, asked for an object
            }
            var value = rows.getObject(column);
            if (value instanceof ResultSet) {
                throw unsupported(column, null);
            }
            if (value instanceof java.sql.Timestamp || isOracleTimestamp(value)) {
                // Not through Timestamp: it moves an hour that does not exist in the JVM's own zone.
                return plain(rows.getObject(column, LocalDateTime.class));
            }
            if (value instanceof java.sql.Time) {
                return time(rows.getString(column)); // Time has no fractions, nor more than 24 hours
            }
            checkSize(column, value);
            var plain = plain(value);
            return plain == null || isPlain(plain) ? plain : described(column);
        } catch (IllegalArgumentException | LinkageError e) {
            throw unsupported(column, e);
        }
    }

    /** The current row's value in a column (1-based), as a file writes it. */
    public Object text(int column) throws SQLException {
        if (types.get(column - 1) == Types.ARRAY) {
            return rows.getString(column);
        }
        if (types.get(column - 1) == Types.TIMESTAMP && rows.getObject(column) instanceof Object value
                && isOracleTimestamp(value)) {
            return value.toString();
        }
        var value = value(column);
        return value instanceof BigDecimal decimal ? decimal.toPlainString() : value;
    }

    /** Judged before it is read, or written as base64. */
    private void checkSize(int column, Object value) throws SQLException {
        if (!forTheProcess) {
            return;
        }
        var bytes = value instanceof Blob blob ? blob.length() : value instanceof byte[] array ? array.length : 0;
        if ((bytes + 2) / 3 * 4 > InputLimits.MAX_VALUE_LENGTH) {
            throw tooLarge(column, "holds " + bytes + " bytes, more than fit in a process variable ("
                    + InputLimits.MAX_VALUE_LENGTH + " characters, as base64)");
        }
        if (value instanceof Clob clob && clob.length() > InputLimits.MAX_TOTAL_LENGTH) {
            throw tooLarge(column, "holds " + clob.length() + " characters, over the limit of "
                    + InputLimits.MAX_TOTAL_LENGTH);
        }
    }

    private TaskFailure tooLarge(int column, String what) {
        return new TaskFailure("RESULT_TOO_LARGE", "column '" + labels.get(column - 1) + "' " + what
                + ": leave it out of the query, or extract it to a file; nothing was committed", false);
    }

    /** As the others are written; a time no clock shows stays as the database says it. */
    private static String time(String text) {
        try {
            return LocalTime.parse(text).toString();
        } catch (DateTimeParseException e) {
            return text;
        }
    }

    /** The driver's own text for a type nobody here knows (an interval, a row id). */
    private String described(int column) throws SQLException {
        String text;
        try {
            text = rows.getString(column);
        } catch (SQLException e) {
            if (rows.getStatement().getConnection().isValid(5)) {
                throw unsupported(column, e);
            }
            throw e;
        }
        if (text == null) {
            throw unsupported(column, null);
        }
        return text;
    }

    private TaskFailure unsupported(int column, Throwable cause) {
        var failure = new TaskFailure("UNSUPPORTED_TYPE", "column '" + labels.get(column - 1) + "' is of type "
                + typeNames.get(column - 1) + ", which cannot be read: convert it in the SQL; nothing was committed", false);
        if (cause != null) {
            failure.initCause(cause);
        }
        return failure;
    }

    private static boolean isOracleTimestamp(Object value) {
        return value != null && "oracle.sql.TIMESTAMP".equals(value.getClass().getName());
    }

    private static boolean isPlain(Object value) {
        return value instanceof String || value instanceof Number || value instanceof Boolean
                || value instanceof List || value instanceof Map;
    }

    /** A JDBC value as something JSON writes plainly; one of a type unknown here comes back as it is. */
    static Object plain(Object value) throws SQLException {
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toLocalDateTime().toString();
        if (value instanceof java.sql.Date date) return date.toLocalDate().toString();
        if (value instanceof java.sql.Time time) return time.toLocalTime().toString();
        if (value instanceof java.time.temporal.TemporalAccessor
                || value instanceof java.time.temporal.TemporalAmount
                || value instanceof java.util.UUID
                || value instanceof Character) return value.toString();
        if (value instanceof byte[] bytes) return Base64.getEncoder().encodeToString(bytes);
        if (value instanceof Blob blob) return plain(blob.getBytes(1, Math.toIntExact(blob.length())));
        if (value instanceof Clob clob) return clob.getSubString(1, Math.toIntExact(clob.length()));
        if (value instanceof SQLXML xml) return xml.getString();
        if (value instanceof java.sql.Array array) {
            return list(array.getArray(), isZoned(0, array.getBaseTypeName()));
        }
        if (value != null && value.getClass().isArray()) return list(value, false);
        // PostgreSQL's class for every type of its own (jsonb, inet, interval…): it prints as its value.
        if (value != null && isPostgresObject(value.getClass())) return value.toString();
        return value;
    }

    private static List<Object> list(Object array, boolean zoned) throws SQLException {
        var list = new ArrayList<>();
        for (int i = 0; array != null && i < java.lang.reflect.Array.getLength(array); i++) {
            var element = java.lang.reflect.Array.get(array, i);
            Object plain;
            if (zoned && element instanceof java.sql.Timestamp timestamp) {
                plain = timestamp.toInstant().atOffset(ZoneOffset.UTC).toString();
            } else if (zoned && element instanceof Object[] nested) {
                plain = list(nested, true);
            } else {
                plain = plain(element);
            }
            if (plain != null && !isPlain(plain)) {
                throw new IllegalArgumentException("an element of type " + element.getClass().getName());
            }
            list.add(plain);
        }
        return list;
    }

    private static boolean isPostgresObject(Class<?> type) {
        for (var c = type; c != null; c = c.getSuperclass()) {
            if (c.getName().equals("org.postgresql.util.PGobject")) return true;
        }
        return false;
    }
}
