package io.mateu.workflow.application.services;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.regex.Pattern;

/**
 * Which texts are numbers, for a fact and for a decision-table cell alike: a plain decimal literal, written
 * the one way that reads back as itself — an optional minus, digits without a leading zero, an optional
 * fraction ({@code 100}, {@code -3}, {@code 99.5}, {@code 0.50}).
 *
 * <p>Everything else is text, on purpose. {@code Double.parseDouble} — what decided this before — also
 * accepts {@code 12D} and {@code 12F} (Java's float suffixes, so two seats became the same number),
 * {@code 1E5}, {@code NaN}, {@code Infinity} and hexadecimal floats, and it reads {@code 0123} as 123 and a
 * twenty-digit account number as the nearest double. A code, a reference or an identifier that happens to
 * be made of digits must still compare as the text it is and come out of a rule as it went in.
 *
 * <p>The numbers themselves are exact: a {@link Long}, a {@link BigInteger} beyond its range, a
 * {@link BigDecimal} when there is a fraction — so {@code 1.10} keeps its scale and no digit is lost.
 */
final class PlainNumbers {

    private static final Pattern PLAIN = Pattern.compile("-?(0|[1-9][0-9]*)(\\.[0-9]+)?");

    /** Longer than any number a rule decides on; beyond it the text is not even examined. */
    private static final int MAX_LENGTH = 64;

    static boolean isNumber(String text) {
        return parse(text) != null;
    }

    /** The number {@code text} is, or null when it is not a plain decimal literal. */
    static Number parse(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_LENGTH || !PLAIN.matcher(text).matches()) {
            return null;
        }
        if (text.indexOf('.') >= 0) {
            var decimal = new BigDecimal(text);
            // "-0.0" would print back as "0.0"
            return text.charAt(0) == '-' && decimal.signum() == 0 ? null : decimal;
        }
        if ("-0".equals(text)) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException beyondLong) {
            return new BigInteger(text);
        }
    }

    private PlainNumbers() {
    }
}
