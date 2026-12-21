package io.mateu.testworker.domain;

import io.mateu.uidl.UserFacingException;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;

import java.util.List;

/**
 * The rows of an override's in-row grids. "+" adds an empty row and a user may leave it there: an
 * empty row is nothing to send, so it is left out wherever an override is built. A row that says
 * something but misses the one thing it needs — a value with no name, a log line with no message —
 * is a mistake worth telling when the override is saved ({@link #check}), rather than dropping.
 */
public final class EditedRows {

    private EditedRows() {
    }

    /** The variables that say something, in order; never null. */
    public static List<Variable> variables(List<Variable> rows) {
        if (rows == null) {
            return List.of();
        }
        return rows.stream().filter(row -> row != null && !(blank(row.name()) && blank(row.value()))).toList();
    }

    /**
     * The log lines that say something, in order; never null. A line whose type was left empty is
     * an {@code Info} line, as a row typed in the grid starts with no type chosen.
     */
    public static List<LogLine> logs(List<LogLine> rows) {
        if (rows == null) {
            return List.of();
        }
        return rows.stream()
                .filter(row -> row != null && !(row.type() == null && blank(row.message()) && row.atMs() == null))
                .map(row -> row.type() != null ? row : new LogLine(MessageType.Info, row.message(), row.atMs()))
                .toList();
    }

    /** Refuses the rows that say something but not enough. Called as an override is saved. */
    public static void check(List<Variable> variables, List<LogLine> logs) {
        for (var row : variables(variables)) {
            if (blank(row.name())) {
                throw new UserFacingException("Variable without a name",
                        "One of the variables has a value but no name. Name it, or remove the row.");
            }
        }
        for (var row : logs(logs)) {
            if (blank(row.message())) {
                throw new UserFacingException("Log line without a message",
                        "One of the log lines has no message. Write it, or remove the row.");
            }
        }
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }
}
