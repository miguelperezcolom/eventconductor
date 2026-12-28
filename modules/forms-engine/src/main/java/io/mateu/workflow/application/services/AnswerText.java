package io.mateu.workflow.application.services;

import io.mateu.workflow.json.WholeJson;

import java.util.Collection;
import java.util.Map;

/**
 * An answer as the process variable it becomes, the same wherever it was given — the REST API or a page: text as
 * it is, a number written out ({@code 12345678.90}, never {@code 1.23456789E7}), a list or an object as JSON, which
 * is what a {@code forEach} or an expression reads.
 */
public final class AnswerText {

    private AnswerText() {
    }

    /** The text of {@code answer}; null for none. */
    public static String of(Object answer) {
        if (answer == null) {
            return null;
        }
        if (answer instanceof Double d && d.toString().indexOf('E') > 0) {
            // A double says 0.0005 as 5.0E-4: that zero is not a digit anybody wrote.
            return WholeJson.plain(new java.math.BigDecimal(d.toString()).stripTrailingZeros());
        }
        if (answer instanceof Number number) {
            return WholeJson.plain(number);
        }
        if (answer instanceof Map || answer instanceof Collection || answer.getClass().isArray()) {
            try {
                return WholeJson.write(answer);
            } catch (com.fasterxml.jackson.core.JsonProcessingException notJson) {
                return String.valueOf(answer);
            }
        }
        return String.valueOf(answer);
    }
}
