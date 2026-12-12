package io.mateu.workflow.domain.services;

import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.template.Templates;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A step's {@code input} and {@code output} mappings (ACTION, USER_TASK, RULE, PROCESS) — the same
 * reference language as every payload template in a definition ({@link Templates}, {@link TemplateContext}).
 *
 * <ul>
 *   <li><b>input</b>: name → structured template, rendered against the process as it stands (a forEach
 *       iteration's item included). The step receives exactly these variables.</li>
 *   <li><b>output</b>: name → JEXL expression, evaluated over what the step returned — each returned variable
 *       by name, all of them as {@code result} — laid over the process variables, {@code process},
 *       {@code step}, {@code now} and {@code businessKey}. Exactly these variables reach the process.</li>
 * </ul>
 *
 * <p>A value is stored as a process variable stores any: text as is, numbers and booleans as their text,
 * structure as JSON. One that renders or evaluates to null is refused (write {@code ${x ?? ''}} for an
 * optional one): a mapping that silently drops a value is a step that silently does something else.
 */
public final class StepIoMapping {

    /** A mapping that could not be rendered or evaluated; the message names the entry. */
    public static final class MappingException extends RuntimeException {
        public MappingException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The name the returned variables go by, all together, in an output expression. */
    public static final String RESULT = "result";

    private StepIoMapping() {
    }

    /**
     * What the step receives: its {@code input} rendered, or {@code variables} unchanged when it maps none.
     *
     * @param scope a forEach iteration's typed item and index, or null
     */
    public static List<Variable> input(Step step, Process process, String stepExecutionId, Map<String, Object> scope,
                                       List<Variable> variables) {
        if (step == null || step.input() == null) {
            return variables;
        }
        var context = structured(TemplateContext.of(process, step, stepExecutionId, scope), process, scope);
        var mapped = new ArrayList<Variable>();
        for (var entry : step.input().entrySet()) {
            Object value;
            try {
                value = Templates.render(entry.getValue(), context);
            } catch (Templates.TemplateException e) {
                throw new MappingException("input '" + entry.getKey() + "': " + e.getMessage(), e);
            }
            if (value == null) {
                throw new MappingException("input '" + entry.getKey() + "' rendered to null (is the variable set?"
                        + " write ${x ?? ''} for an optional one)", null);
            }
            mapped.add(new Variable(entry.getKey(), MultiInstance.asVariableValue(value)));
        }
        return mapped;
    }

    /**
     * What reaches the process: its {@code output} evaluated over {@code returned}, or {@code returned}
     * unchanged when it maps none.
     */
    public static List<Variable> output(Step step, List<Variable> returned, Process process, String stepExecutionId) {
        if (step == null || step.output() == null) {
            return returned;
        }
        var result = new LinkedHashMap<String, Object>();
        if (returned != null) {
            returned.forEach(variable -> result.put(variable.name(), MultiInstance.structured(variable.value())));
        }
        var context = structured(TemplateContext.of(process, step, stepExecutionId), process, null);
        // What the step returned wins over a process variable of the same name: it is what the mapping is about.
        result.forEach(context::put);
        context.put(RESULT, result);
        // The canonical names stay canonical, whatever a worker returned.
        var canonical = TemplateContext.of(process, step, stepExecutionId);
        for (var name : TemplateContext.CANONICAL_NAMES) {
            context.put(name, canonical.get(name));
        }
        var mapped = new ArrayList<Variable>();
        for (var entry : step.output().entrySet()) {
            Object value;
            try {
                value = Templates.render("${" + entry.getValue() + "}", context);
            } catch (Templates.TemplateException e) {
                throw new MappingException("output '" + entry.getKey() + "': " + e.getMessage(), e);
            }
            if (value == null) {
                throw new MappingException("output '" + entry.getKey() + "': '" + entry.getValue()
                        + "' evaluated to null (did the step return it? write \"x ?? ''\" for an optional one)", null);
            }
            mapped.add(new Variable(entry.getKey(), MultiInstance.asVariableValue(value)));
        }
        return mapped;
    }

    /**
     * The template context with every process variable whose text is a JSON object or array read as that
     * structure, so a mapping reads {@code booking.total} off a variable that holds a booking. A forEach
     * scope is laid over it again (already typed). The canonical names are left as they are.
     */
    private static Map<String, Object> structured(Map<String, Object> context, Process process, Map<String, Object> scope) {
        var view = new HashMap<String, Object>(context);
        if (process != null && process.getVariables() != null) {
            for (var variable : process.getVariables()) {
                if (!TemplateContext.CANONICAL_NAMES.contains(variable.name())) {
                    view.put(variable.name(), MultiInstance.structured(variable.value()));
                }
            }
        }
        if (scope != null) {
            view.putAll(scope);
        }
        return view;
    }

    /** The names the problems of an output block's expressions are reported under, for import-time checks. */
    public static List<String> outputProblems(Step step, String where) {
        var problems = new ArrayList<String>();
        if (step == null || step.output() == null) {
            return problems;
        }
        step.output().forEach((name, expression) ->
                problems.addAll(Templates.expressionProblems(expression, where + " output." + name)));
        return problems;
    }
}
