package io.mateu.workflow.worker.sql;

import io.mateu.workflow.worker.api.TaskFailure;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A job parameter — {@code name} or {@code name:type} — and the conversion of its process variable
 * before binding. Types: string (default), integer, number, boolean, date, time, timestamp (with its offset, or
 * without one for a column that has none), binary (base64). A missing or malformed value is a non-retryable
 * failure ({@code MISSING_PARAMETER}, {@code BAD_PARAMETER}).
 */
public record SqlParameter(String name, String type) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final List<String> TYPES = List.of("string", "integer", "number", "boolean", "date", "timestamp",
            "time", "binary");

    /**
     * @param owner the configuration key of the job, for the error message
     * @throws IllegalArgumentException for a bad name or type
     */
    public static SqlParameter parse(String owner, String spec) {
        var colon = spec.indexOf(':');
        var name = (colon < 0 ? spec : spec.substring(0, colon)).trim();
        var type = colon < 0 ? "string" : spec.substring(colon + 1).trim().toLowerCase(Locale.ROOT);
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(owner + ": '" + spec + "' is not a parameter name");
        }
        if (!TYPES.contains(type)) {
            throw new IllegalArgumentException(owner + ": parameter " + name + " has type '" + type
                    + "'; use string, integer, number, boolean, date, time, timestamp or binary");
        }
        return new SqlParameter(name, type);
    }

    public static List<SqlParameter> parseAll(String owner, List<String> specs) {
        return specs == null ? List.of() : specs.stream().map(spec -> parse(owner, spec)).toList();
    }

    /** Binds every parameter from the process variables. */
    public static MapSqlParameterSource bind(List<SqlParameter> parameters, Map<String, Object> variables) {
        var source = new MapSqlParameterSource();
        var values = variables == null ? Map.<String, Object>of() : variables;
        for (var parameter : parameters) {
            if (!values.containsKey(parameter.name())) {
                throw new TaskFailure("MISSING_PARAMETER", "the process has no variable '" + parameter.name()
                        + "' for parameter :" + parameter.name(), false);
            }
            source.addValue(parameter.name(), parameter.convert(values.get(parameter.name())));
        }
        return source;
    }

    /** An ISO date and time: with its offset, {@code +02} included, or without one. */
    public static Object dateTime(String text) {
        try {
            return OffsetDateTime.parse(text);
        } catch (DateTimeParseException e) {
            return DateTimeFormatter.ISO_DATE_TIME.parseBest(text, OffsetDateTime::from, LocalDateTime::from);
        }
    }

    public Object convert(Object value) {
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
                case "timestamp" -> dateTime(text);
                case "time" -> DateTimeFormatter.ISO_TIME.parseBest(text, OffsetTime::from, LocalTime::from);
                case "binary" -> Base64.getDecoder().decode(text);
                default -> String.valueOf(value);
            };
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw new TaskFailure("BAD_PARAMETER", "variable '" + name + "' is not a " + type + ": '" + text + "'", false);
        }
    }
}
