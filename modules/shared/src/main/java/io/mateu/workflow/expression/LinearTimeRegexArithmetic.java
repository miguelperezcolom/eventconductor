package io.mateu.workflow.expression;

import java.math.BigDecimal;
import java.math.BigInteger;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import org.apache.commons.jexl3.JexlArithmetic;
import org.apache.commons.jexl3.JexlOperator;

/**
 * The arithmetic every JEXL engine in the product runs with, so {@code =~} cannot be used to burn
 * an orchestration thread.
 *
 * <p>{@link ExpressionGuard} already refuses an expression that is enormous, and the engines
 * refuse one that loops. What neither refuses is an expression that is small, loop-free and still
 * runs for years: {@code 'aaaaaaaaaaaaaaaaaaaaaaaaab' =~ '(a+)+$'} is 40 characters of
 * catastrophic backtracking in {@code java.util.regex}. Since a workflow definition and a rule
 * catalogue are both untrusted input — they arrive from a git import or an editor — that is a
 * denial of service anyone who can write a definition can reach.
 *
 * <p>So the match runs on RE2, which has no backtracking and is linear in the length of the input
 * by construction. The pattern above returns false immediately instead of never.
 *
 * <h2>The operator keeps its meaning</h2>
 *
 * <p>Only the engine changes. In JEXL, {@code =~} against a pattern is an <em>anchored,
 * whole-string</em> match, because its own {@code contains} calls {@code Matcher.matches()}:
 * {@code 'hello world' =~ 'world'} is false, and only {@code '.*world.*'} makes it true. RE2J
 * offers {@code matches()} and {@code find()}, and reaching for the latter here would quietly
 * turn every guard in every existing definition into a substring test — and invert the ones
 * written with {@code !~}, which is what decides whether a step runs.
 *
 * <h2>What RE2 will not accept</h2>
 *
 * <p>The linear-time guarantee is bought by dropping the constructs that make backtracking
 * necessary at all: <b>lookahead and lookbehind</b> ({@code (?=…)}, {@code (?!…)}, {@code (?<=…)})
 * and <b>backreferences</b> ({@code \1}). A pattern using one is refused, with a message that says
 * which construct and why rather than the bare "invalid pattern" that would send someone looking
 * for a typo in a pattern that is perfectly valid Java.
 *
 * <p>Refusing is deliberate, and the alternative was considered: falling back to
 * {@code java.util.regex} for those patterns would hand the ReDoS vector straight back, since a
 * hostile definition would simply include a lookahead to opt out of the protection. Bounding that
 * fallback with a timeout means a watchdog thread per evaluation on the hot path. Neither is worth
 * it for constructs no guard we have ever written uses — and a lookahead can nearly always be
 * rewritten as a plain alternation.
 *
 * <p>The refusal is an ordinary exception, so it meets the callers' existing fail-closed handling:
 * the guard does not evaluate, and the step does not run.
 */
public class LinearTimeRegexArithmetic extends JexlArithmetic {

    public LinearTimeRegexArithmetic(boolean strict) {
        super(strict);
    }

    /**
     * A map literal keeps the order it is written in. JEXL builds {@code {'a': 1, 'b': 2}} as a {@link java.util.HashMap},
     * whose order is an accident of hashing; anything that serialises the map — {@code formEncode} building a form
     * body, {@code jsonStringify}, a {@code TRANSFORM} writing JSON — would then send its members in an order nobody
     * wrote. A {@link java.util.LinkedHashMap} makes the result the declared order, the same on every render.
     */
    @Override
    public MapBuilder mapBuilder(int size) {
        return mapBuilder(size, false);
    }

    @Override
    public MapBuilder mapBuilder(int size, boolean extended) {
        var map = new java.util.LinkedHashMap<Object, Object>(Math.max(size, 1) * 2);
        return new MapBuilder() {
            @Override
            public void put(Object key, Object value) {
                map.put(key, value);
            }

            @Override
            public Object create() {
                return map;
            }
        };
    }

    /**
     * {@code +}, with the text it makes charged to the evaluation's {@link ExpressionBudget}. Concatenation is
     * the one operator that allocates in proportion to its operands, and inside a lambda it does so once per
     * item: {@code map(1..1000000, x -> big + x)} is a million copies of a variable. A list or a map on either
     * side is written out by {@code toString}, so it is weighed first — a list of a million references to one
     * string is small until then.
     */
    @Override
    public Object add(Object left, Object right) {
        if (left instanceof CharSequence || right instanceof CharSequence) {
            ExpressionBudget.weighed(left);
            ExpressionBudget.weighed(right);
        }
        requireBoundedOperands(left, right);
        return ExpressionBudget.produced(bounded(super.add(left, right)));
    }

    /**
     * The operator behind {@code =~} and {@code !~}.
     *
     * <p>JEXL calls this with the operands swapped from how they are written: {@code left =~ right}
     * arrives as {@code contains(right, left)}, so the pattern is the container.
     */
    @Override
    public Boolean contains(Object container, Object value) {
        if (container == null || value == null) {
            return false;
        }
        if (container instanceof java.util.regex.Pattern pattern) {
            return matches(pattern.pattern(), value);
        }
        if (container instanceof CharSequence pattern) {
            // CharSequence, not String: this is the type JEXL's own implementation tests for, and
            // a guard that builds its pattern by concatenation hands us something else.
            return matches(pattern.toString(), value);
        }
        // Not a regex at all — membership in a collection, a map or an array. Left to JEXL, which
        // is the only thing that knows what its own operator means for those.
        var held = super.contains(container, value);
        return Boolean.FALSE.equals(held) ? (Boolean) holdsTheSameDecimal(container, value) : held;
    }

    /**
     * Membership of a decimal in a list whatever its trailing zeros: the decimals of a JSON value are read exactly
     * ({@code BigDecimal}, where {@code 1.10} and {@code 1.1} are not {@code equals}), and {@code 1.1 =~ prices}
     * finds the {@code 1.10} it always found.
     */
    private boolean holdsTheSameDecimal(Object container, Object value) {
        return isDecimal(value) && container instanceof java.util.Collection<?> items && items.stream()
                .anyMatch(item -> isDecimal(item) && (item instanceof BigDecimal || value instanceof BigDecimal)
                        && equals(item, value));
    }

    private static boolean isDecimal(Object value) {
        return value instanceof BigDecimal || value instanceof Double || value instanceof Float;
    }

    /**
     * A text that is a number in decimal notation, against a number: compared as exact decimals, for {@code <},
     * {@code <=}, {@code >}, {@code >=}, {@code ==} and {@code !=}, whichever side the text is on.
     *
     * <p>Process variables are text, so this is what {@code amount > 1000} compares. JEXL reads the text as whatever
     * the number is: as a {@code long} against {@code 1000}, which {@code "1200.50"} is not — the comparison threw,
     * and a guard that throws counts as false — and through a {@code double} for equality, which makes an identifier
     * of more than 2^53 differ from itself and equal its neighbour. Everything else is left to JEXL: two texts, two
     * numbers, a text that is not a number, an empty one, a boolean, null.
     */
    @Override
    protected int compare(Object left, Object right, JexlOperator operator) {
        if ((left instanceof String && right instanceof Number) || (left instanceof Number && right instanceof String)) {
            var l = exact(left);
            var r = l == null ? null : exact(right);
            if (r != null) {
                return l.compareTo(r);
            }
        }
        return super.compare(left, right, operator);
    }

    /** The exact value of a number, or of a text in decimal notation; null when it is neither, or out of bounds. */
    private static BigDecimal exact(Object value) {
        try {
            return switch (value) {
                case String text when text.length() <= MAX_NUMBER_TEXT && isDecimalNotation(text.trim()) ->
                        (BigDecimal) bounded(new BigDecimal(text.trim()));
                case BigDecimal decimal -> (BigDecimal) bounded(decimal);
                case BigInteger integer -> new BigDecimal((BigInteger) bounded(integer));
                // As written (0.1 is 0.1), not the binary fraction behind it; NaN and the infinities are not numbers here.
                case Double d -> Double.isFinite(d) ? new BigDecimal(d.toString()) : null;
                case Float f -> Float.isFinite(f) ? new BigDecimal(f.toString()) : null;
                case Long l -> BigDecimal.valueOf(l);
                case Integer i -> BigDecimal.valueOf(i);
                case Short s -> BigDecimal.valueOf(s);
                case Byte b -> BigDecimal.valueOf(b);
                default -> null;
            };
        } catch (ArithmeticException | NumberFormatException outOfBounds) {
            return null;
        }
    }

    private Boolean matches(String pattern, Object value) {
        try {
            var text = value.toString();
            // Linear in the text, but still work: inside a lambda it is done once per item.
            ExpressionBudget.text(text.length());
            return Pattern.compile(pattern).matcher(text).matches();
        } catch (PatternSyntaxException e) {
            throw new UnsupportedRegexException(pattern, e);
        }
    }

    /**
     * A pattern RE2 will not run. Extends {@link RuntimeException} on purpose: every call site
     * fails closed on {@code catch (Exception)}, so a definition with an unsupported pattern
     * stops its own step rather than the engine.
     */
    /**
     * A null operand is false, not an error — this is what {@code &&} and {@code ||} consult, and
     * it is one of the two halves that make an undefined variable falsy.
     */
    @Override
    public boolean toBoolean(Object val) {
        return val != null && super.toBoolean(val);
    }

    /**
     * The other half: the operators that only need a truth value tolerate a null operand, and
     * every other operator does not.
     *
     * <p>An undefined variable used to throw, so both {@code x} and {@code !x} were false at once
     * and a two-way branch had no eligible side — the process stopped dead rather than taking the
     * negative branch. Fixing that is one line on the engine ({@code strict(false)}) plus this,
     * and this is the part that is easy to get wrong. Measured on JEXL 3.7.0:
     *
     * <pre>
     *   strict=true,  arithmetic=true   missing -&gt; THROWS   !missing -&gt; THROWS
     *   strict=false, arithmetic=true   missing -&gt; null     !missing -&gt; THROWS
     *   strict=false, arithmetic=false  missing -&gt; null     !missing -&gt; true, and amount/0 -&gt; 0.0
     * </pre>
     *
     * The middle row is why {@code strict(false)} alone fixes nothing: the negation still throws,
     * which is exactly the case that strands a process. The last row is why the arithmetic must not
     * simply be relaxed: JEXL then swallows every arithmetic error, and no override puts that back
     * because the interpreter catches what {@code divide} throws before the caller sees it.
     *
     * <p>Overriding {@code not} or {@code controlNullOperand} does not work either — the
     * interpreter asks {@code isStrict(operator)} before it dispatches, so neither is reached.
     *
     * <p>So comparison and negation go quiet on null, and arithmetic stays loud. Which means
     * {@code amount + missing} still fails, deliberately: JavaScript would hand you {@code NaN} and
     * route the process on it, and {@code amount / 0} still fails, which HARD-RULE-08 requires.
     */
    @Override
    public boolean isStrict(JexlOperator operator) {
        return switch (operator) {
            case NOT, AND, OR, EQ, EQSTRICT, LT, LTE, GT, GTE, CONDITION, EMPTY, SIZE -> false;
            default -> super.isStrict(operator);
        };
    }

    /**
     * What a string has to look like to be read as a number when the other operand is one: decimal notation,
     * with an optional sign, fraction and exponent.
     *
     * <p>JEXL reads such a string with {@code Double.parseDouble}, which is Java's own literal syntax and so
     * also takes the float suffixes ({@code 12D}, {@code 12F}), hexadecimal floats, {@code NaN} and
     * {@code Infinity}. A seat called {@code 12D} then equalled 12, and equalled seat {@code 12F}. None of
     * those is a number anybody wrote as one: here they are text, exactly as {@code VIP} is.
     */
    static boolean isDecimalNotation(String text) {
        // A single left-to-right pass (no regular expression): the text is a variable's value, as long as the
        // engine's input limits allow, and a backtracking matcher took quadratic time on a long digit run.
        int i = 0, n = text.length();
        if (i < n && (text.charAt(i) == '+' || text.charAt(i) == '-')) i++;
        int integerDigits = 0;
        while (i < n && isDigit(text.charAt(i))) { i++; integerDigits++; }
        int fractionDigits = 0;
        if (i < n && text.charAt(i) == '.') {
            i++;
            while (i < n && isDigit(text.charAt(i))) { i++; fractionDigits++; }
        }
        if (integerDigits == 0 && fractionDigits == 0) return false;
        if (i < n && (text.charAt(i) == 'e' || text.charAt(i) == 'E')) {
            i++;
            if (i < n && (text.charAt(i) == '+' || text.charAt(i) == '-')) i++;
            int exponentDigits = 0;
            while (i < n && isDigit(text.charAt(i))) { i++; exponentDigits++; }
            if (exponentDigits == 0) return false;
        }
        return i == n;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /**
     * The longest text read as a number: far above any amount, quantity or key, and short enough that reading it,
     * and doing exact arithmetic with what it says, stays fast. {@code BigInteger} and {@code BigDecimal} take time
     * that grows faster than the length of what they parse; a million-digit text took tens of seconds per operator.
     */
    public static final int MAX_NUMBER_TEXT = 1_000;

    /** The most digits, before or after the point, a number in exact arithmetic may have. */
    public static final int MAX_NUMBER_DIGITS = 1_000;

    private static void requireDecimalNotation(Object val) {
        requireBoundedText(val);
        if (val instanceof String text && !text.isEmpty() && !isDecimalNotation(text.trim())) {
            throw new CoercionException("Not a number: (" + text + ")");
        }
    }

    /** A text longer than {@link #MAX_NUMBER_TEXT} is not read as a number (as {@code 12D} is not). */
    private static void requireBoundedText(Object val) {
        if (val instanceof CharSequence text && text.length() > MAX_NUMBER_TEXT) {
            throw new CoercionException("Not a number: a text of " + text.length() + " characters (a number is read from"
                    + " at most " + MAX_NUMBER_TEXT + ")");
        }
    }

    /** A number beyond {@link #MAX_NUMBER_DIGITS} digits, or a scale beyond it ({@code 1e999999999}), is refused. */
    static Object bounded(Object value) {
        if (value instanceof BigInteger integer) {
            // bitLength · log10(2): an upper bound of the digits, without writing them out
            if (integer.bitLength() > MAX_NUMBER_DIGITS * 3.33) throw outOfRange();
        } else if (value instanceof BigDecimal decimal) {
            long scale = decimal.scale();
            long precision = decimal.precision();
            if (Math.abs(scale) > MAX_NUMBER_DIGITS || precision > MAX_NUMBER_DIGITS
                    || Math.abs(precision - scale) > MAX_NUMBER_DIGITS) {
                throw outOfRange();
            }
        }
        return value;
    }

    private static void requireBoundedOperands(Object left, Object right) {
        bounded(left);
        bounded(right);
    }

    private static ArithmeticException outOfRange() {
        return new ArithmeticException("Number out of range: more than " + MAX_NUMBER_DIGITS
                + " digits before or after the point");
    }

    @Override
    protected BigInteger toBigInteger(boolean strict, Object val) {
        requireBoundedText(val); // the notation as JEXL reads it (as in 2.55): only the length is new
        return (BigInteger) bounded(super.toBigInteger(strict, val));
    }

    @Override
    public BigInteger toBigInteger(Object val) {
        requireBoundedText(val); // the notation as JEXL reads it (as in 2.55): only the length is new
        return (BigInteger) bounded(super.toBigInteger(val));
    }

    @Override
    protected BigDecimal toBigDecimal(boolean strict, Object val) {
        requireBoundedText(val); // the notation as JEXL reads it (as in 2.55): only the length is new
        return (BigDecimal) bounded(super.toBigDecimal(strict, val));
    }

    @Override
    public BigDecimal toBigDecimal(Object val) {
        requireBoundedText(val); // the notation as JEXL reads it (as in 2.55): only the length is new
        return (BigDecimal) bounded(super.toBigDecimal(val));
    }

    @Override
    protected double toDouble(boolean strict, Object val) {
        requireDecimalNotation(val);
        return super.toDouble(strict, val);
    }

    @Override
    protected long toLong(boolean strict, Object val) {
        requireDecimalNotation(val);
        return super.toLong(strict, val);
    }

    @Override
    protected int toInteger(boolean strict, Object val) {
        requireDecimalNotation(val);
        return super.toInteger(strict, val);
    }

    @Override
    public Object subtract(Object left, Object right) {
        requireBoundedOperands(left, right);
        return bounded(super.subtract(left, right));
    }

    @Override
    public Object multiply(Object left, Object right) {
        requireBoundedOperands(left, right);
        return bounded(super.multiply(left, right));
    }

    @Override
    public Object divide(Object left, Object right) {
        requireBoundedOperands(left, right);
        return bounded(super.divide(left, right));
    }

    @Override
    public Object mod(Object left, Object right) {
        requireBoundedOperands(left, right);
        return bounded(super.mod(left, right));
    }

    @Override
    public Object negate(Object val) {
        bounded(val);
        return super.negate(val);
    }

    /** {@code <<}: a shift beyond {@link #MAX_NUMBER_DIGITS} · 3.33 bits would write out more digits than allowed. */
    @Override
    public Object shiftLeft(Object left, Object right) {
        requireBoundedOperands(left, right);
        if (left instanceof BigInteger && right instanceof Number shift && Math.abs(shift.longValue()) > MAX_NUMBER_DIGITS * 3.33) {
            throw outOfRange();
        }
        return bounded(super.shiftLeft(left, right));
    }

    @Override
    public double toDouble(Object val) {
        requireDecimalNotation(val);
        return super.toDouble(val);
    }

    @Override
    public long toLong(Object val) {
        requireDecimalNotation(val);
        return super.toLong(val);
    }

    @Override
    public int toInteger(Object val) {
        requireDecimalNotation(val);
        return super.toInteger(val);
    }

    public static class UnsupportedRegexException extends RuntimeException {

        UnsupportedRegexException(String pattern, Throwable cause) {
            super(explain(pattern), cause);
        }

        private static String explain(String pattern) {
            var reason = usesLookaround(pattern)
                    ? " It uses lookahead or lookbehind, which RE2 does not support: the engine"
                    + " matches in linear time, and that is what pays for it. An alternation or an"
                    + " explicit '.*' can usually say the same thing."
                    : usesBackreference(pattern)
                    ? " It uses a backreference, which RE2 does not support: the engine matches in"
                    + " linear time, and that is what pays for it."
                    : " Check it against RE2 syntax, which is a subset of Java's.";
            return "The regular expression '" + pattern + "' cannot be evaluated." + reason;
        }

        private static boolean usesLookaround(String pattern) {
            return pattern.contains("(?=") || pattern.contains("(?!")
                    || pattern.contains("(?<=") || pattern.contains("(?<!");
        }

        private static boolean usesBackreference(String pattern) {
            for (var i = 0; i < pattern.length() - 1; i++) {
                if (pattern.charAt(i) == '\\' && Character.isDigit(pattern.charAt(i + 1))) {
                    return true;
                }
            }
            return false;
        }
    }
}
