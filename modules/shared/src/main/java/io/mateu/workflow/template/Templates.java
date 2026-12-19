package io.mateu.workflow.template;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.analysis.TemplateSyntax;
import io.mateu.workflow.expression.ExpressionGuard;
import io.mateu.workflow.expression.LinearTimeRegexArithmetic;
import org.apache.commons.jexl3.JexlEngine;
import org.apache.commons.jexl3.JexlFeatures;
import org.apache.commons.jexl3.MapContext;
import org.apache.commons.jexl3.introspection.JexlPermissions;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Payload templates: a process's state rendered into the body of a call, the data of an event or a
 * reply. JEXL expressions in {@code ${…}}, evaluated in the same sandbox as every other expression
 * in a definition (RESTRICTED permissions, no loops or side effects, lambdas only as arguments of the
 * function library, bounded size and nesting) — a template comes from a definition, which may come
 * from git. The function library ({@link io.mateu.workflow.template.functions.TemplateFunctions}) is
 * available without a prefix: {@code ${sum(items, i -> i.price)}}.
 *
 * <p><b>Structured</b> ({@link #render}): maps and lists are walked; a string leaf that is exactly one
 * expression keeps the expression's type (a number stays a number, a list a list — and a variable
 * whose text is a JSON object or array is parsed, since process variables are strings); a string with
 * text around its expressions is interpolated into a string; anything else is a constant. The result is
 * always valid JSON. <b>Text</b> ({@link #renderText}): interpolation only, for XML, form bodies and
 * the like.
 *
 * <p>A template that cannot be rendered throws {@link TemplateException}: a payload is something a
 * caller or a consumer receives, so it never fails into a silently empty value.
 */
public final class Templates {

    private static final JexlFeatures FEATURES = new JexlFeatures()
            .loops(false).lambda(true).newInstance(false).script(false)
            .annotation(false).pragma(false).sideEffectGlobal(false).sideEffect(false);

    private static final JexlEngine JEXL = io.mateu.workflow.expression.ExpressionSandbox
            .builder(io.mateu.workflow.expression.JsonFunctions.PERMISSIONS)
            .namespaces(io.mateu.workflow.expression.JsonFunctions.NAMESPACES)
            .features(FEATURES)
            .create();

    private static final ObjectMapper JSON = new ObjectMapper();

    /** A template that could not be parsed or evaluated. */
    public static final class TemplateException extends RuntimeException {
        public TemplateException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private Templates() {
    }

    /** Renders a structured template (a map, a list, a string or a constant) against {@code context}. */
    public static Object render(Object template, Map<String, ?> context) {
        if (template instanceof String text) {
            return renderLeaf(text, context);
        }
        if (template instanceof Map<?, ?> map) {
            var rendered = new LinkedHashMap<String, Object>();
            map.forEach((key, value) -> rendered.put(String.valueOf(key), render(value, context)));
            return rendered;
        }
        if (template instanceof Collection<?> list) {
            var rendered = new ArrayList<>(list.size());
            list.forEach(item -> rendered.add(render(item, context)));
            return rendered;
        }
        return template;
    }

    /** Renders a text template: every {@code ${…}} replaced by its value's text ({@code null} → empty). */
    public static String renderText(String template, Map<String, ?> context) {
        if (template == null || !TemplateSyntax.isTemplate(template)) {
            return template;
        }
        var out = new StringBuilder();
        for (var segment : parse(template)) {
            if (segment.expression()) {
                var value = evaluate(segment.text(), context);
                out.append(value == null ? "" : textOf(value));
            } else {
                out.append(segment.text());
            }
        }
        return out.toString();
    }

    /**
     * Renders the {@code path} of a request: text interpolation, with every value percent-encoded as <b>one path
     * segment</b>. A value is data, and data must not be able to change where a request goes: rendered as it
     * is, a {@code bookingId} of {@code ../admin/refunds?confirm=true&x=} turns {@code /charges/${bookingId}}
     * into another resource with a query of its own, called with the connection's credential. Encoded,
     * {@code /}, {@code ?}, {@code #} and the rest are characters of the id ({@code %2F}, {@code %3F}, …).
     *
     * <p>Two things are left alone. The template's own text is the author's and is not touched. And an
     * expression that calls {@code urlEncode} is the author doing the encoding — and deciding what sits between
     * the encoded parts — so its value is used as written rather than encoded twice.
     *
     * <p>A value that is exactly {@code .} or {@code ..} is refused: encoding cannot make a dot segment mean
     * anything but "this directory" or "the one above".
     */
    public static String renderPath(String template, Map<String, ?> context) {
        return renderAddress(template, context, false);
    }

    /**
     * Renders an absolute {@code url} the same way as {@link #renderPath}, except for an expression the template
     * <em>begins</em> with: that one is the address itself ({@code ${callbackUrl}},
     * {@code ${pmsBaseUrl}/bookings/${bookingId}}) and is used as written; every later value is a value
     * inside it and is encoded.
     */
    public static String renderUrl(String template, Map<String, ?> context) {
        return renderAddress(template, context, true);
    }

    private static final java.util.regex.Pattern ENCODED_BY_AUTHOR = java.util.regex.Pattern.compile("\\burlEncode\\s*\\(");

    private static String renderAddress(String template, Map<String, ?> context, boolean leadingExpressionIsTheAddress) {
        if (template == null || !TemplateSyntax.isTemplate(template)) {
            return template;
        }
        var out = new StringBuilder();
        boolean first = true;
        for (var segment : parse(template)) {
            if (!segment.expression()) {
                out.append(segment.text());
            } else {
                var value = evaluate(segment.text(), context);
                var text = value == null ? "" : textOf(value);
                if ((first && leadingExpressionIsTheAddress) || ENCODED_BY_AUTHOR.matcher(segment.text()).find()) {
                    out.append(text);
                } else if (text.equals(".") || text.equals("..")) {
                    throw new TemplateException("${" + segment.text() + "} could not be used in a path: its value is '"
                            + text + "', which is not a name but a way to another path", null);
                } else {
                    var encoded = io.mateu.workflow.template.functions.TemplateFunctions.percentEncode(text);
                    // ':' and '@' are ordinary characters of a path or a query (RFC 3986 pchar) and ids are made
                    // of them ("19:abc@thread.tacv2", "parent:7eb7…"); before the path begins they would name a
                    // port or a user, so there they stay encoded. Every '%' of the value is "%25" by now, so
                    // these two sequences can only be what the encoder made of those characters.
                    out.append(pastTheAuthority(out) ? encoded.replace("%3A", ":").replace("%40", "@") : encoded);
                }
            }
            first = false;
        }
        return out.toString();
    }

    /** Whether what has been written so far already reached the path (or the query) of the address. */
    private static boolean pastTheAuthority(CharSequence written) {
        var text = written.toString();
        int scheme = text.indexOf("://");
        var rest = scheme >= 0 ? text.substring(scheme + 3) : text.startsWith("//") ? text.substring(2) : text;
        return rest.indexOf('/') >= 0 || rest.indexOf('?') >= 0;
    }

    /** The rendered structured template as JSON text. */
    public static String renderJson(Object template, Map<String, ?> context) {
        try {
            return JSON.writeValueAsString(render(template, context));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new TemplateException("The rendered template is not representable as JSON", e);
        }
    }

    /**
     * Problems with a template's expressions — every one must parse — for validation at build and
     * import time. Undefined variables are not problems: they are runtime data.
     *
     * @param where a label for the messages, e.g. {@code "step 'charge' body"}
     */
    public static List<String> problems(Object template, String where) {
        var problems = new ArrayList<String>();
        List<Map.Entry<String, String>> expressions;
        try {
            expressions = TemplateSyntax.expressions(template, where);
        } catch (TemplateSyntax.TemplateSyntaxException e) {
            return List.of(where + ": " + e.getMessage());
        }
        for (var expression : expressions) {
            try {
                ExpressionGuard.check(expression.getValue(), expression.getKey());
                JEXL.createExpression(expression.getValue());
            } catch (RuntimeException e) {
                problems.add(expression.getKey() + ": ${" + expression.getValue() + "} is not a valid expression ("
                        + firstLine(e.getMessage()) + ")");
            }
        }
        return problems;
    }

    /** Problems with one bare JEXL expression (not a template): it must parse. Empty when it does or is blank. */
    public static List<String> expressionProblems(String expression, String where) {
        if (expression == null || expression.isBlank()) {
            return List.of();
        }
        try {
            ExpressionGuard.check(expression, where);
            JEXL.createExpression(expression);
            return List.of();
        } catch (RuntimeException e) {
            return List.of(where + ": '" + expression + "' is not a valid expression (" + firstLine(e.getMessage()) + ")");
        }
    }

    private static Object renderLeaf(String text, Map<String, ?> context) {
        if (!TemplateSyntax.isTemplate(text)) {
            return text;
        }
        var single = TemplateSyntax.singleExpression(text);
        if (single != null) {
            return typed(evaluate(single, context));
        }
        return renderText(text, context);
    }

    /** A string that is a JSON object or array (process variables are strings) becomes that structure. */
    private static Object typed(Object value) {
        if (value instanceof String text) {
            var trimmed = text.strip();
            if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
                try {
                    return io.mateu.workflow.json.WholeJson.read(trimmed);
                } catch (Exception notJson) {
                    return text;
                }
            }
        }
        return value;
    }

    private static Object evaluate(String expression, Map<String, ?> context) {
        try {
            ExpressionGuard.check(expression, "template");
            var jexlContext = new MapContext();
            if (context != null) {
                context.forEach(jexlContext::set);
            }
            return ExpressionGuard.failClosed("template", () ->
                    io.mateu.workflow.expression.ExpressionBudget.weighed(JEXL.createExpression(expression).evaluate(jexlContext)));
        } catch (RuntimeException e) {
            throw new TemplateException("${" + expression + "} could not be evaluated: " + reason(e), e);
        }
    }

    private static List<TemplateSyntax.Segment> parse(String template) {
        try {
            return TemplateSyntax.parse(template);
        } catch (TemplateSyntax.TemplateSyntaxException e) {
            throw new TemplateException(e.getMessage(), e);
        }
    }

    private static String textOf(Object value) {
        if (value instanceof Map<?, ?> || value instanceof Collection<?>) {
            try {
                return JSON.writeValueAsString(value);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                return String.valueOf(value);
            }
        }
        return String.valueOf(value);
    }

    /**
     * What went wrong, in words: a library function's own complaint ("sum: expected a list, …") rather
     * than JEXL's wrapper around it ("JEXL error : sum").
     */
    private static String reason(Throwable error) {
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if ((cause instanceof IllegalArgumentException || cause instanceof ExpressionGuard.ExpressionRejectedException
                    || cause instanceof LinearTimeRegexArithmetic.UnsupportedRegexException)
                    && !(cause instanceof org.apache.commons.jexl3.JexlException)) {
                return firstLine(cause.getMessage());
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return firstLine(error.getMessage());
    }

    private static String firstLine(String message) {
        if (message == null) {
            return "no detail";
        }
        var newline = message.indexOf('\n');
        return newline < 0 ? message : message.substring(0, newline);
    }
}
