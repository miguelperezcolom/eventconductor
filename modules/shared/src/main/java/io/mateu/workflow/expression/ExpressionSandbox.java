package io.mateu.workflow.expression;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import org.apache.commons.jexl3.JexlArithmetic;
import org.apache.commons.jexl3.JexlBuilder;
import org.apache.commons.jexl3.JexlException;
import org.apache.commons.jexl3.JexlOperator;
import org.apache.commons.jexl3.introspection.JexlMethod;
import org.apache.commons.jexl3.introspection.JexlPermissions;
import org.apache.commons.jexl3.introspection.JexlPropertyGet;
import org.apache.commons.jexl3.introspection.JexlPropertySet;
import org.apache.commons.jexl3.introspection.JexlUberspect;

import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which methods of a value an expression may call, for the values every expression handles: text, numbers,
 * lists and maps.
 *
 * <p>{@link JexlPermissions#RESTRICTED} decides which <em>classes</em> an expression can reach, and it keeps
 * reflection, the file system and the network out. It has nothing to say about what the classes it allows
 * can be made to do, and {@code java.lang.String} is one of them: {@code 'ab'.repeat(2147483647)} is two
 * gigabytes, {@code name.matches('(.*a){25}')} is {@code java.util.regex} backtracking for hours — the
 * very thing {@link LinearTimeRegexArithmetic} took away from {@code =~} — {@code '%999999999d'.formatted(1)}
 * and {@code text.indent(2000000000)} allocate whatever they are told to, {@code (1..2000000000).toArray()}
 * materialises a range, {@code total.pow(999999999)} never comes back, and {@code list.addAll(list)} inside a
 * lambda doubles a list forty times.
 *
 * <p>So for those receivers the rule is an allowlist rather than a list of the dangerous names somebody
 * thought of, and it is applied where JEXL resolves a method, whatever engine is asking:
 * <ul>
 *   <li><b>Text</b> — the methods that read or cut a string ({@code startsWith}, {@code substring},
 *       {@code toUpperCase}, …) run as they are, and what they return is charged to the evaluation's
 *       {@linkplain ExpressionBudget text budget}. {@code matches}, {@code replaceAll}, {@code replaceFirst}
 *       and {@code split} keep working but run on RE2 — linear time, the same engine and the same syntax as
 *       {@code =~}; {@code replace} and {@code repeat} run within the text budget. Anything else
 *       ({@code format}, {@code formatted}, {@code indent}, {@code intern}, {@code getBytes}, streams) is
 *       refused.</li>
 *   <li><b>Lists, sets, maps and ranges</b> — read-only: {@code size}, {@code isEmpty}, {@code contains},
 *       {@code get}, {@code containsKey}, {@code keySet}, {@code values} and the like. A method that changes
 *       one, copies one or walks one against another is refused; the function library does that work, and
 *       meters it.</li>
 *   <li><b>Numbers</b> — conversions and comparisons. Arithmetic is the operators', which run under a
 *       bounded precision; {@code pow}, {@code shiftLeft}, {@code setScale} and {@code toPlainString} are
 *       refused.</li>
 * </ul>
 * Any other object (a fact a rule was handed, say) is reached under {@code RESTRICTED} exactly as before.
 *
 * <p>A refused method throws — it does not quietly evaluate to null, which is what JEXL does with a method
 * it cannot find and would turn a guard false without a word.
 */
public final class ExpressionSandbox {

    /**
     * Left to the permissions, which already make it a dead end ({@code ''.getClass()} hands back a class nothing
     * can be called on, and the chain reads as null): how that door is shut is theirs to say, not this list's.
     */
    private static final String REFLECTION = "getClass";

    private static final Set<String> TEXT_METHODS = Set.of(
            "length", "isEmpty", "isBlank", "charAt", "codePointAt", "startsWith", "endsWith", "contains",
            "indexOf", "lastIndexOf", "substring", "subSequence", "trim", "strip", "stripLeading", "stripTrailing",
            "toLowerCase", "toUpperCase", "equals", "equalsIgnoreCase", "compareTo", "compareToIgnoreCase",
            "contentEquals", "concat", "hashCode", "toString", "regionMatches", REFLECTION);

    /** Text methods served here instead of by {@code String}: bounded, and on RE2 where a pattern is involved. */
    private static final Set<String> TEXT_METHODS_BOUNDED = Set.of(
            "matches", "replaceAll", "replaceFirst", "replace", "split", "repeat");

    private static final Set<String> TEXT_PROPERTIES = Set.of("empty", "blank");

    private static final Set<String> COLLECTION_METHODS = Set.of(
            "size", "isEmpty", "contains", "containsKey", "containsValue", "get", "getOrDefault", "getFirst",
            "getLast", "first", "last", "indexOf", "lastIndexOf", "keySet", "values", "entrySet", "getMin",
            "getMax", "equals", "hashCode", REFLECTION);

    private static final Set<String> NUMBER_METHODS = Set.of(
            "intValue", "longValue", "doubleValue", "floatValue", "shortValue", "byteValue", "intValueExact",
            "longValueExact", "toString", "equals", "hashCode", "compareTo", "abs", "negate", "signum", "scale",
            "precision", "stripTrailingZeros", "max", "min", "isNaN", "isInfinite", REFLECTION);

    /**
     * What JEXL falls back to when a value has no such method: the arithmetic's own function of that name, so
     * {@code ['ES', 'PT'].contains(country)} and {@code (1..5).size()} work on an array and a range, which
     * have no methods. Only these; the arithmetic's other public methods are its own business.
     */
    private static final Set<String> ARITHMETIC_FUNCTIONS = Set.of("size", "isEmpty", "contains", "startsWith", "endsWith");

    private ExpressionSandbox() {
    }

    /**
     * A builder with everything the product's engines share: the linear-time arithmetic, these method rules
     * over {@code permissions}, and the falsy (non-strict) reading of a missing variable. The caller adds its
     * features and namespaces.
     */
    public static JexlBuilder builder(JexlPermissions permissions) {
        return builder(permissions, new LinearTimeRegexArithmetic(true));
    }

    /**
     * {@link #builder(JexlPermissions)} with an arithmetic of the caller's: a subclass of the shared one that
     * adds its own reading of an operator (the rule engine's typed equality). It is given here rather than set
     * on the builder afterwards because the fallback to the arithmetic's functions has to be allowed to see
     * that very class.
     */
    public static JexlBuilder builder(JexlPermissions permissions, LinearTimeRegexArithmetic ownArithmetic) {
        var reflective = new JexlBuilder().permissions(permissions).create().getUberspect();
        // RESTRICTED allows no class of ours, the arithmetic included — which left the fallback above resolving
        // to nothing, and `['ES', 'PT'].contains(country)` evaluating to null without a word.
        var arithmetic = new JexlBuilder()
                .permissions(new JexlPermissions.ClassPermissions(permissions,
                        LinearTimeRegexArithmetic.class, ownArithmetic.getClass()))
                .create().getUberspect();
        return new JexlBuilder()
                .arithmetic(ownArithmetic)
                .uberspect(new Methods(reflective, arithmetic))
                .permissions(permissions)
                .cache(512)
                .strict(false);
    }

    /** A method an expression asked for and may not have. */
    public static final class MethodRefusedException extends ExpressionGuard.ExpressionRejectedException {
        public MethodRefusedException(String message) {
            super(message);
        }
    }

    private static final class Methods implements JexlUberspect {

        private final JexlUberspect reflective;
        private final JexlUberspect arithmetic;

        Methods(JexlUberspect reflective, JexlUberspect arithmetic) {
            this.reflective = reflective;
            this.arithmetic = arithmetic;
        }

        @Override
        public JexlMethod getMethod(Object receiver, String name, Object... arguments) {
            if (receiver instanceof String text) {
                if (TEXT_METHODS_BOUNDED.contains(name)) {
                    return new Call((self, args) -> boundedText((String) self, name, args));
                }
                var method = reflective.getMethod(text, name, arguments);
                if (method == null || TEXT_METHODS.contains(name)) {
                    return method == null ? null : new Call((self, args) -> ExpressionBudget.produced(method.invoke(self, args)));
                }
                return refused("text", name, "use the function library (regexReplace, split, join, …) instead");
            }
            if (receiver instanceof Collection<?> || receiver instanceof Map<?, ?>) {
                var method = reflective.getMethod(receiver, name, arguments);
                if (method == null || COLLECTION_METHODS.contains(name)) {
                    return method;
                }
                return refused("a list or a map", name,
                        "an expression reads them; the function library (map, filter, merge, …) builds new ones");
            }
            if (receiver instanceof Number) {
                var method = reflective.getMethod(receiver, name, arguments);
                if (method == null || NUMBER_METHODS.contains(name)) {
                    return method;
                }
                return refused("a number", name, "use the arithmetic operators instead");
            }
            if (receiver instanceof JexlArithmetic) {
                return ARITHMETIC_FUNCTIONS.contains(name) ? arithmetic.getMethod(receiver, name, arguments) : null;
            }
            return reflective.getMethod(receiver, name, arguments);
        }

        @Override
        public JexlPropertyGet getPropertyGet(Object receiver, Object identifier) {
            return getPropertyGet(null, receiver, identifier);
        }

        @Override
        public JexlPropertyGet getPropertyGet(List<PropertyResolver> resolvers, Object receiver, Object identifier) {
            // `text.bytes` is getBytes(): a copy of the text, per call, that no meter sees.
            if (receiver instanceof String && identifier instanceof String property && !TEXT_PROPERTIES.contains(property)) {
                return null;
            }
            return reflective.getPropertyGet(resolvers, receiver, identifier);
        }

        @Override
        public JexlPropertySet getPropertySet(Object receiver, Object identifier, Object argument) {
            return reflective.getPropertySet(receiver, identifier, argument);
        }

        @Override
        public JexlPropertySet getPropertySet(List<PropertyResolver> resolvers, Object receiver, Object identifier,
                                              Object argument) {
            return reflective.getPropertySet(resolvers, receiver, identifier, argument);
        }

        @Override
        public JexlMethod getConstructor(Object constructor, Object... arguments) {
            return reflective.getConstructor(constructor, arguments);
        }

        @Override
        public Iterator<?> getIterator(Object collection) {
            return reflective.getIterator(collection);
        }

        @Override
        public JexlArithmetic.Uberspect getArithmetic(JexlArithmetic arithmetic) {
            return reflective.getArithmetic(arithmetic);
        }

        @Override
        public JexlOperator.Uberspect getOperator(JexlArithmetic arithmetic) {
            return reflective.getOperator(arithmetic);
        }

        @Override
        public Class<?> getClassByName(String className) {
            return reflective.getClassByName(className);
        }

        @Override
        public List<PropertyResolver> getResolvers(JexlOperator operator, Object receiver) {
            return reflective.getResolvers(operator, receiver);
        }

        @Override
        public ClassLoader getClassLoader() {
            return reflective.getClassLoader();
        }

        @Override
        public void setClassLoader(ClassLoader loader) {
            reflective.setClassLoader(loader);
        }

        @Override
        public int getVersion() {
            return reflective.getVersion();
        }
    }

    private static JexlMethod refused(String receiver, String name, String instead) {
        return new Call((self, args) -> {
            throw new MethodRefusedException("the method " + name + "() of " + receiver
                    + " is not available in an expression: " + instead);
        });
    }

    private static Object boundedText(String self, String name, Object[] args) {
        int count = args == null ? 0 : args.length;
        switch (name) {
            case "matches" -> {
                if (count == 1) {
                    ExpressionBudget.text(self.length());
                    return pattern(args[0]).matcher(self).matches();
                }
            }
            case "replaceAll", "replaceFirst" -> {
                if (count == 2) {
                    return replaceMatches(self, pattern(args[0]), text(args[1]), "replaceFirst".equals(name));
                }
            }
            case "replace" -> {
                if (count == 2 && args[0] != null && args[1] != null) {
                    return replaceLiteral(self, text(args[0]), text(args[1]));
                }
            }
            case "split" -> {
                if (count == 1 || (count == 2 && args[1] instanceof Number)) {
                    ExpressionBudget.text(2L * self.length());
                    var parts = pattern(args[0]).split(self, count == 2 ? ((Number) args[1]).intValue() : 0);
                    ExpressionBudget.steps(parts.length);
                    return parts;
                }
            }
            case "repeat" -> {
                if (count == 1 && args[0] instanceof Number times) {
                    if (times.longValue() < 0) {
                        throw new IllegalArgumentException("repeat: the count is negative: " + times);
                    }
                    // Charged before a character is allocated: this is the call that asks for gigabytes.
                    ExpressionBudget.text(Math.multiplyExact(times.longValue(), (long) self.length()));
                    return self.repeat(times.intValue());
                }
            }
            default -> {
            }
        }
        throw new MethodRefusedException("the method " + name + "() of text does not take those arguments in an expression");
    }

    /**
     * Every match (or the first) replaced, on RE2, the result checked against the text budget as it grows: a
     * replacement that repeats the match ({@code $0$0$0$0}) multiplies the input.
     */
    public static String replaceMatches(String text, Pattern pattern, String replacement, boolean firstOnly) {
        ExpressionBudget.text(text.length());
        var matcher = pattern.matcher(text);
        var out = new StringBuilder();
        int charged = 0;
        while (matcher.find()) {
            matcher.appendReplacement(out, replacement);
            ExpressionBudget.text(out.length() - charged);
            charged = out.length();
            if (firstOnly) {
                break;
            }
        }
        matcher.appendTail(out);
        ExpressionBudget.text(out.length() - charged);
        return out.toString();
    }

    private static String replaceLiteral(String text, String target, String replacement) {
        ExpressionBudget.text(text.length());
        if (target.isEmpty()) {
            // Java puts the replacement between every character: the one shape that is quadratic.
            ExpressionBudget.text(Math.multiplyExact((long) text.length() + 1, (long) replacement.length()));
            return text.replace(target, replacement);
        }
        var out = new StringBuilder();
        int from = 0;
        int at;
        while ((at = text.indexOf(target, from)) >= 0) {
            out.append(text, from, at).append(replacement);
            ExpressionBudget.text(replacement.length());
            from = at + target.length();
        }
        return out.append(text, from, text.length()).toString();
    }

    private static Pattern pattern(Object source) {
        var pattern = text(source);
        try {
            return Pattern.compile(pattern);
        } catch (PatternSyntaxException e) {
            throw new LinearTimeRegexArithmetic.UnsupportedRegexException(pattern, e);
        }
    }

    private static String text(Object value) {
        if (value == null) {
            throw new IllegalArgumentException("a text argument is null");
        }
        return value.toString();
    }

    @FunctionalInterface
    private interface Body {
        Object apply(Object receiver, Object[] arguments) throws Exception;
    }

    /**
     * A method as JEXL calls one. Never cached on the parse tree: the rule depends on what the receiver is,
     * and the same node meets a string in one evaluation and a list in the next.
     */
    private static final class Call implements JexlMethod {

        private final Body body;

        Call(Body body) {
            this.body = body;
        }

        @Override
        public Object invoke(Object receiver, Object... arguments) throws Exception {
            return body.apply(receiver, arguments);
        }

        @Override
        public Object tryInvoke(String name, Object receiver, Object... arguments) throws JexlException.TryFailed {
            return JexlEngineTryFailed.INSTANCE;
        }

        @Override
        public boolean tryFailed(Object result) {
            return true;
        }

        @Override
        public boolean isCacheable() {
            return false;
        }

        @Override
        public Class<?> getReturnType() {
            return Object.class;
        }
    }

    private enum JexlEngineTryFailed {
        INSTANCE
    }
}
