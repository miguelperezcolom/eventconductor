package io.mateu.workflow.application.services;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.json.WholeJson;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns String/String process {@link Variable}s into typed facts: numbers,
 * booleans and JSON payloads are coerced, and dotted names ({@code order.total})
 * become nested maps so JEXL expressions can navigate them — and turns a rule's
 * outputs back into variable values ({@link #asVariableValue}).
 *
 * <p>The two directions are inverses: a variable a rule only passes on comes back
 * as the text it was. That is why a number is only a plain decimal literal (see
 * {@link PlainNumbers}), held exactly, and why a JSON payload is only a text that
 * is one JSON object or array from its first character to its last.
 */
public class FactCoercer {

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN);
    /** Fractions as BigDecimal, like the facts read from plain variables: {@code 1.10} stays 1.10. */
    private static final ObjectReader PAYLOAD = WholeJson.reader(JSON)
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    public Map<String, Object> toFacts(List<Variable> variables) {
        Map<String, Object> facts = new LinkedHashMap<>();
        if (variables != null) {
            variables.forEach(variable -> put(facts, variable.name(), coerce(variable.value())));
        }
        return facts;
    }

    public Object coerce(String value) {
        if (value == null) {
            return null;
        }
        var trimmed = value.trim();
        if ("true".equals(trimmed) || "false".equals(trimmed)) {
            return Boolean.parseBoolean(trimmed);
        }
        var number = PlainNumbers.parse(trimmed);
        if (number != null) {
            return number;
        }
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                return PAYLOAD.readValue(trimmed);
            } catch (Exception ignored) {
            }
        }
        return value;
    }

    /**
     * A rule output as the process variable it becomes: text as it is, a number in plain notation
     * (never {@code 1E+3}), a map, a list or an array as JSON — what {@link #coerce} reads back.
     */
    public static String asVariableValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal.toPlainString();
        }
        if (value instanceof Map || value instanceof Collection || value.getClass().isArray()) {
            try {
                return JSON.writeValueAsString(value);
            } catch (Exception notJson) {
                return String.valueOf(value);
            }
        }
        return String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private void put(Map<String, Object> facts, String name, Object value) {
        if (name == null || name.isBlank()) {
            return;
        }
        var parts = name.split("\\.");
        var target = facts;
        for (int i = 0; i < parts.length - 1; i++) {
            var next = target.computeIfAbsent(parts[i], key -> new LinkedHashMap<String, Object>());
            if (!(next instanceof Map)) {
                next = new LinkedHashMap<String, Object>();
                target.put(parts[i], next);
            }
            target = (Map<String, Object>) next;
        }
        target.put(parts[parts.length - 1], value);
    }
}
