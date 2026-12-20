package io.mateu.workflow.infra.in.ui;

import io.mateu.uidl.UserFacingException;
import io.mateu.workflow.domain.aggregates.Variable;

import java.util.List;

/**
 * The variables typed into a form's grid. The rows are edited in place, so "+" adds an empty one and a user may
 * leave it there: an empty row is nothing to set, and a value with no name is a mistake worth telling rather than
 * dropping.
 */
public final class VariableRows {

    private VariableRows() {
    }

    /** The rows that say something, in order; never null. */
    public static List<Variable> listed(List<Variable> rows) {
        if (rows == null) {
            return List.of();
        }
        var listed = rows.stream().filter(row -> row != null && !(blank(row.name()) && blank(row.value()))).toList();
        for (var row : listed) {
            if (blank(row.name())) {
                throw new UserFacingException("Variable without a name",
                        "One of the variables has a value but no name. Name it, or remove the row.");
            }
        }
        return listed;
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }
}
