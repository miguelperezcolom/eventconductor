package io.mateu.workflow.expression;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.jexl3.introspection.JexlPermissions;

/**
 * The namespaces available to sandboxed expressions: {@code json:parse(…)}, and the function library
 * ({@link io.mateu.workflow.template.functions.TemplateFunctions}) without a prefix. Every JEXL engine
 * that evaluates a definition's expressions uses {@link #PERMISSIONS} and {@link #NAMESPACES}.
 */
public final class JsonFunctions {
    public static final JexlPermissions PERMISSIONS = new JexlPermissions.ClassPermissions(
            JexlPermissions.RESTRICTED, JsonFunctions.class,
            io.mateu.workflow.template.functions.TemplateFunctions.class);
    public static final java.util.Map<String, Object> NAMESPACES = namespaces();

    private static java.util.Map<String, Object> namespaces() {
        var namespaces = new java.util.HashMap<String, Object>();
        namespaces.put("json", new JsonFunctions());
        // The null namespace: functions called without a prefix. A class with a JexlContext constructor,
        // instantiated per evaluation, so a lambda passed to it reads the expression's variables.
        namespaces.put(null, io.mateu.workflow.template.functions.TemplateFunctions.class);
        return java.util.Collections.unmodifiableMap(namespaces);
    }
    private static final ObjectMapper JSON = new ObjectMapper();

    public Object parse(String text) {
        if (text == null) return null;
        ExpressionBudget.text(text.length());
        try {
            return JSON.readValue(text, Object.class);
        } catch (Exception error) {
            throw new IllegalArgumentException("Invalid JSON", error);
        }
    }
}
