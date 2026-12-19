package io.mateu.workflow.application.services;

import java.util.List;

/**
 * Compiles a decision-table cell into a JEXL condition over its input column.
 * <ul>
 *   <li>{@code *} or blank → always true (returns null: no condition)</li>
 *   <li>{@code > >= < <= != ==} prefix → {@code <input> <cell>}</li>
 *   <li>numeric literal → numeric equality. A number is what {@link PlainNumbers} says it is — the same
 *       test {@link FactCoercer} applies to a fact, so a cell and a variable holding the same text are
 *       always the same kind of value: {@code 12F}, {@code 0123} and {@code 1E5} are text on both sides</li>
 *   <li>quoted literal → equality as written</li>
 *   <li>anything else → string equality</li>
 * </ul>
 */
public class CellConditionCompiler {

    private static final List<String> OPERATORS = List.of(">=", "<=", "!=", "==", ">", "<");

    /** Returns the JEXL condition for the cell, or null if the cell always matches. */
    public String compile(String input, String cell) {
        if (cell == null) {
            return null;
        }
        var trimmed = cell.trim();
        if (trimmed.isEmpty() || "*".equals(trimmed)) {
            return null;
        }
        for (var operator : OPERATORS) {
            if (trimmed.startsWith(operator)) {
                return input + " " + operator + " " + trimmed.substring(operator.length()).trim();
            }
        }
        if (PlainNumbers.isNumber(trimmed)) {
            // A fraction is compared exactly (JEXL's B suffix: a BigDecimal literal), as the fact holds it.
            return input + " == " + trimmed + (trimmed.indexOf('.') >= 0 ? "B" : "");
        }
        if (isQuoted(trimmed)) {
            return input + " == " + trimmed;
        }
        return input + " == '" + trimmed.replace("'", "\\'") + "'";
    }

    private boolean isQuoted(String value) {
        return value.length() >= 2 && value.startsWith("'") && value.endsWith("'");
    }
}
