package io.mateu.workflow.search;

/**
 * A text a caller typed, as a SQL {@code LIKE} pattern that matches it literally.
 *
 * <p>{@code %} and {@code _} are wildcards to {@code LIKE}, and a filter's text is not a pattern: a
 * business key filter of {@code ord_1} has to find {@code ord_1} and not {@code ordX1}, and one of
 * {@code %} has to find the keys with a percent sign in them rather than every process there is. That
 * matters most where a filter selects what an operation acts on — a batch cancels what its filter
 * matches.
 *
 * <p>Escaped with {@code !}, which every statement using one of these must name ({@code like ? escape
 * '!'}): the default escape character differs by database — a backslash on PostgreSQL and MariaDB,
 * none on Oracle — and a backslash inside a SQL literal is itself read differently by each.
 */
public final class LikePattern {

    /** The escape character these patterns are written with; statements name it: {@code escape '!'}. */
    public static final char ESCAPE = '!';

    private LikePattern() {
    }

    /** The pattern matching the values that contain {@code text}, compared in lower case. */
    public static String containing(String text) {
        return "%" + escape(text.toLowerCase()) + "%";
    }

    /** The pattern matching the values that start with {@code text}. */
    public static String startingWith(String text) {
        return escape(text) + "%";
    }

    /** {@code text} with the characters {@code LIKE} reads as wildcards, and the escape itself, escaped. */
    public static String escape(String text) {
        return text.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }
}
