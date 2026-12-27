package io.mateu.workflow.application.services;

import org.springframework.transaction.TransactionSystemException;

import java.sql.SQLException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * What a database that answers, and refuses, means by it — read from the failure's whole chain, for the drivers say it
 * with their own codes and Spring translates none of these into anything transient.
 */
public final class DatabaseRefusals {

    /** Why a database takes no writes for now. Both end without anything of ours changing. */
    public enum Reason {
        /** A replica after a switchover, a server set read-only, a managed one that does it when its disk is nearly full. */
        READ_ONLY("read-only"),
        /** The disk, the tablespace or the user's quota is full. */
        NO_SPACE("no-space");

        private final String tag;

        Reason(String tag) {
            this.tag = tag;
        }

        public String tag() {
            return tag;
        }
    }

    private static final int MAX_DEPTH = 20;

    private static final Pattern ORACLE_CODE = Pattern.compile("ORA-(\\d{5})");

    private DatabaseRefusals() {
    }

    /** Why the database takes no writes now, or null when {@code failure} says nothing of the kind. */
    public static Reason writesRefused(Throwable failure) {
        return first(failure, DatabaseRefusals::reasonOf);
    }

    /**
     * Whether a statement was larger than the server takes ({@code max_allowed_packet}, MariaDB and MySQL). The driver
     * closes the connection over it and reports a connection failure, but the same statement fails every time.
     */
    public static boolean statementTooLarge(Throwable failure) {
        return statementLimit(failure) != null;
    }

    /** What the server, or the engine before asking it, said of a statement that is too large; null when it is not that. */
    public static String statementLimit(Throwable failure) {
        return first(failure, sql -> sql.getErrorCode() == 1153 && !isOracle(sql)
                || String.valueOf(sql.getMessage()).contains("max_allowed_packet") ? String.valueOf(sql.getMessage()) : null);
    }

    private static <T> T first(Throwable failure, java.util.function.Function<SQLException, T> reading) {
        var depth = 0;
        for (var cause = failure; cause != null && depth++ < MAX_DEPTH; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                var links = 0;
                for (var e = sql; e != null && links++ < MAX_DEPTH; e = e.getNextException()) {
                    var found = reading.apply(e);
                    if (found != null) {
                        return found;
                    }
                }
            }
            // The rollback failed too, over the same thing; what it was for is kept apart from the cause.
            if (cause instanceof TransactionSystemException rollback && rollback.getApplicationException() != null) {
                var found = first(rollback.getApplicationException(), reading);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static boolean isOracle(SQLException sql) {
        return String.valueOf(sql.getMessage()).contains("ORA-");
    }

    private static Reason reasonOf(SQLException sql) {
        if (isOracle(sql)) {
            var codes = ORACLE_CODE.matcher(sql.getMessage());
            while (codes.find()) {
                var reason = oracle(Integer.parseInt(codes.group(1)));
                if (reason != null) {
                    return reason;
                }
            }
            return null;
        }
        var state = sql.getSQLState();
        if ("25006".equals(state)) {
            return Reason.READ_ONLY;        // PostgreSQL, and MariaDB in a read-only transaction
        }
        if ("53100".equals(state)) {
            return Reason.NO_SPACE;         // PostgreSQL: disk full
        }
        var message = String.valueOf(sql.getMessage()).toLowerCase(Locale.ROOT);
        return switch (sql.getErrorCode()) {    // MariaDB and MySQL
            case 1021, 1114 -> Reason.NO_SPACE;
            case 1030 -> message.contains("error 28 ") || message.contains("no space left") ? Reason.NO_SPACE : null;
            case 1836 -> Reason.READ_ONLY;
            // "running with the --read-only option": the code is also that of any other option in the way.
            case 1290 -> message.contains("read-only") || message.contains("read_only") ? Reason.READ_ONLY : null;
            default -> null;
        };
    }

    private static Reason oracle(int code) {
        return switch (code) {
            // Quota; no extent in the tablespace for a table, an index, undo, temporary or a LOB; undo space; the
            // archive destination; the size a free edition is limited to.
            case 1536, 1650, 1651, 1652, 1653, 1654, 1655, 1658, 1659, 1683, 1688, 1691, 1692, 30036, 257, 12954 ->
                    Reason.NO_SPACE;
            // The database, or the tablespace, is open read-only.
            case 16000, 1647, 372 -> Reason.READ_ONLY;
            default -> null;
        };
    }
}
