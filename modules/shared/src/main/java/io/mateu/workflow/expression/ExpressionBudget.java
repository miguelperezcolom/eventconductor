package io.mateu.workflow.expression;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Collection;
import java.util.Map;
import java.util.function.Supplier;

/**
 * How much work one evaluation of one expression may do, whatever the expression is.
 *
 * <p><b>Why.</b> {@link ExpressionGuard} bounds what an expression <em>looks like</em> (its length, its
 * nesting, where a lambda may stand); nothing bounded what it <em>does</em>. The function library takes
 * lambdas and JEXL has ranges, so a short, loop-free, perfectly well-formed expression could still run for
 * minutes on an orchestration thread or take the whole heap:
 * {@code map(1..9, a -> map(1..9, b -> … ))} eight deep is 43 million calls, {@code sum(1..2000000000)}
 * materialised two thousand million integers, and {@code map(1..1000000, x -> big + x)} keeps a million
 * copies of a variable.
 *
 * <p><b>What is metered.</b> One budget is opened per evaluation (by {@link ExpressionGuard#failClosed},
 * which every engine already wraps an evaluation in) and three meters run against it:
 * <ul>
 *   <li><b>steps</b> — one for every item a library function reads from a list, a map or a range, and one for
 *       every call of a lambda. Nested lambdas therefore multiply against the same budget, and a range is
 *       charged for its size <em>before</em> anything is materialised. {@value #DEFAULT_MAX_STEPS} by default;
 *       override {@code eventconductor.expression.max-steps}.</li>
 *   <li><b>text</b> — the characters of every piece of text the expression produces: a {@code +}
 *       concatenation, the result of a library function or of a method called on a string, JSON it parses or
 *       writes, and what a list or a map it returns would serialise to. {@value #DEFAULT_MAX_TEXT} by default
 *       (sixteen times the longest value a variable may hold); override
 *       {@code eventconductor.expression.max-text}.</li>
 *   <li><b>time</b> — {@value #DEFAULT_MAX_MILLIS} ms of the evaluating thread's own CPU time by default
 *       (override {@code eventconductor.expression.max-millis}), looked at on every charge. CPU time rather
 *       than the wall clock, so a garbage collection or a starved CI machine cannot fail a guard that did
 *       nothing wrong; where the JVM cannot measure it (a virtual thread), the wall clock is used.</li>
 * </ul>
 *
 * <p>Whatever is not metered is bounded by the source: an expression has no loop, no assignment and at most
 * {@link ExpressionGuard#MAX_LENGTH} characters, so outside a lambda every node runs once.
 *
 * <p><b>Running out</b> throws {@link BudgetExceededException}, an ordinary exception: the one evaluation
 * fails and the caller's fail-closed handling applies — the guard does not hold, the template does not
 * render — exactly as for an expression that would not parse. There is no watchdog thread: the meters are
 * read by the code doing the work, on the thread doing it.
 */
public final class ExpressionBudget {

    static final long DEFAULT_MAX_STEPS = 1_000_000L;
    static final long DEFAULT_MAX_TEXT = 16_777_216L;
    static final long DEFAULT_MAX_MILLIS = 2_000L;

    /** Items read plus lambda calls one evaluation may spend. Override: {@code eventconductor.expression.max-steps}. */
    public static final long MAX_STEPS = Long.getLong("eventconductor.expression.max-steps", DEFAULT_MAX_STEPS);

    /** Characters of text one evaluation may produce. Override: {@code eventconductor.expression.max-text}. */
    public static final long MAX_TEXT = Long.getLong("eventconductor.expression.max-text", DEFAULT_MAX_TEXT);

    /** CPU milliseconds one evaluation may take. Override: {@code eventconductor.expression.max-millis}. */
    public static final long MAX_MILLIS = Long.getLong("eventconductor.expression.max-millis", DEFAULT_MAX_MILLIS);

    private static final ThreadLocal<ExpressionBudget> CURRENT = new ThreadLocal<>();
    private static final ThreadMXBean THREADS = cpuClock();

    private final String what;
    private long steps;
    private long text;
    private final long startedNanos = System.nanoTime();
    private long nextTimeCheckNanos = startedNanos + MAX_MILLIS * 1_000_000L;
    /** The thread's CPU time when the first charge arrived; -1 when it cannot be measured. */
    private long startedCpuNanos = Long.MIN_VALUE;
    private BudgetExceededException exhausted;

    private ExpressionBudget(String what) {
        this.what = what;
    }

    /**
     * Runs one evaluation against a fresh budget. An evaluation started from inside another (there is none
     * today) shares the outer one's, so nesting can never be a way to a second allowance.
     */
    static <T> T within(String what, Supplier<T> evaluation) {
        if (CURRENT.get() != null) {
            return evaluation.get();
        }
        CURRENT.set(new ExpressionBudget(what));
        try {
            return evaluation.get();
        } finally {
            CURRENT.remove();
        }
    }

    /** Charges {@code count} steps: items a function is about to read, or one lambda call. */
    public static void steps(long count) {
        var budget = CURRENT.get();
        if (budget != null) {
            budget.chargeSteps(count);
        }
    }

    /** Charges {@code characters} of text the expression produced, or is about to. */
    public static void text(long characters) {
        var budget = CURRENT.get();
        if (budget != null) {
            budget.chargeText(characters);
        }
    }

    /** {@code value} charged as text when it is text, and handed back: for what a function or a method returns. */
    public static <T> T produced(T value) {
        if (value instanceof CharSequence characters) {
            text(characters.length());
        }
        return value;
    }

    /**
     * Charges what a list, a map or an array would serialise to — every string it reaches, as many times as it
     * reaches it — and stops walking the moment the budget is gone. A value that is cheap to hold can still be
     * ruinous to write: {@code map(1..1000000, x -> big)} is a million references to one string, and a
     * terabyte of JSON. Scalars cost nothing here: a string was charged where it was made.
     */
    public static <T> T weighed(T value) {
        var budget = CURRENT.get();
        if (budget != null && isStructure(value)) {
            budget.weigh(value, 0);
        }
        return value;
    }

    /** Whether an evaluation is being metered on this thread. */
    static boolean open() {
        return CURRENT.get() != null;
    }

    private static boolean isStructure(Object value) {
        return value instanceof Collection<?> || value instanceof Map<?, ?>
                || (value != null && value.getClass().isArray());
    }

    private void weigh(Object value, int depth) {
        if (value instanceof CharSequence characters) {
            chargeText(characters.length());
        } else if (depth > ExpressionGuard.MAX_NESTING * 4) {
            // A structure that holds itself would otherwise be walked until the text meter stops it.
            throw exhaust("returned a value nested too deeply to serialise");
        } else if (value instanceof Map<?, ?> map) {
            chargeText(2L + map.size());
            for (var entry : map.entrySet()) {
                weigh(entry.getKey(), depth + 1);
                weigh(entry.getValue(), depth + 1);
            }
        } else if (value instanceof Collection<?> collection) {
            // A range answers its size without being walked, and is never walked here: size() first.
            chargeText(2L + collection.size());
            for (var item : collection) {
                weigh(item, depth + 1);
            }
        } else if (value != null && value.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(value);
            chargeText(2L + length);
            if (!value.getClass().getComponentType().isPrimitive()) {
                for (var item : (Object[]) value) {
                    weigh(item, depth + 1);
                }
            } else {
                chargeText(4L * length);
            }
        } else {
            chargeText(4);
        }
    }

    private void chargeSteps(long count) {
        if (exhausted != null) {
            throw exhausted;
        }
        steps += Math.max(count, 0);
        if (steps > MAX_STEPS || steps < 0) {
            throw exhaust("did more than " + MAX_STEPS + " steps (one per item read by a function and one per"
                    + " lambda call; eventconductor.expression.max-steps)");
        }
        checkTime();
    }

    private void chargeText(long characters) {
        if (exhausted != null) {
            throw exhausted;
        }
        text += Math.max(characters, 0);
        if (text > MAX_TEXT || text < 0) {
            throw exhaust("produced more than " + MAX_TEXT + " characters of text"
                    + " (eventconductor.expression.max-text)");
        }
        checkTime();
    }

    private void checkTime() {
        if (startedCpuNanos == Long.MIN_VALUE) {
            // Read once, on the first charge: an expression that never calls into the library never pays for it.
            startedCpuNanos = cpuNanos();
            return;
        }
        long now = System.nanoTime();
        if (now - nextTimeCheckNanos < 0) {
            return;
        }
        long allowed = MAX_MILLIS * 1_000_000L;
        long cpu = startedCpuNanos < 0 ? -1 : cpuNanos();
        long used = cpu < 0 ? now - startedNanos : cpu - startedCpuNanos;
        if (used >= allowed) {
            throw exhaust("ran for more than " + MAX_MILLIS + " ms (eventconductor.expression.max-millis)");
        }
        // The wall clock ran ahead of the thread (a pause, a busy machine): look again when the CPU could be spent.
        nextTimeCheckNanos = now + (allowed - used);
    }

    private BudgetExceededException exhaust(String how) {
        // Sticky: once it is gone, every later charge of this evaluation fails the same way, so nothing between
        // the function that noticed and the caller can carry on with the work.
        exhausted = new BudgetExceededException(what + " expression " + how + " and was stopped");
        return exhausted;
    }

    private static long cpuNanos() {
        try {
            return THREADS == null ? -1 : THREADS.getCurrentThreadCpuTime();
        } catch (RuntimeException unsupported) {
            return -1;
        }
    }

    private static ThreadMXBean cpuClock() {
        try {
            var threads = ManagementFactory.getThreadMXBean();
            return threads.isCurrentThreadCpuTimeSupported() && threads.isThreadCpuTimeEnabled() ? threads : null;
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    /** The budget of an evaluation, found in what it threw: JEXL wraps what a function throws. */
    static BudgetExceededException in(Throwable error) {
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof BudgetExceededException exceeded) {
                return exceeded;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return null;
    }

    /** An evaluation that spent its budget. A rejection like any other, so every caller already fails closed on it. */
    public static final class BudgetExceededException extends ExpressionGuard.ExpressionRejectedException {
        public BudgetExceededException(String message) {
            super(message);
        }
    }
}
