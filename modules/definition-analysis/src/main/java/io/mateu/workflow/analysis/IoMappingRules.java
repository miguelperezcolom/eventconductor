package io.mateu.workflow.analysis;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The rules of a step's {@code input} / {@code output} mappings, shared as code by the engine (on import)
 * and the Maven plugin (at build), so both refuse the same definitions with the same words. Whether each
 * expression parses is checked by each side with its own expression engine.
 *
 * <pre>{@code
 * - id: charge
 *   type: ACTION
 *   input:                       # what the worker receives — only this
 *     amount: "${booking.total}"
 *     currency: EUR
 *   output:                      # what reaches the process — only this
 *     chargeId: "id"             # an expression over what the worker returned
 *     chargedAt: "now"
 * }</pre>
 *
 * <ul>
 *   <li>On ACTION, USER_TASK, RULE and PROCESS. HTTP_CALL and LLM_CALL map inside their own block
 *       ({@code http.input}/{@code http.output}, {@code llm.output}), AGENT with {@code agent.input} and
 *       {@code agent.outputVariable}: a step-level mapping there is refused, pointing at the block.</li>
 *   <li>{@code input}: name → structured template (a leaf that is exactly one {@code ${…}} keeps its type).
 *       When present the step receives only these variables.</li>
 *   <li>{@code output}: name → JEXL expression over what the step returned (and the process). When present
 *       only these variables reach the process. Not together with {@code outputVariables}.</li>
 *   <li>Names are variable names ({@code [A-Za-z_][A-Za-z0-9_]*}), not starting with {@code __}, not a
 *       name every template already reads ({@code process}, {@code step}, {@code now},
 *       {@code businessKey}), and not one the engine adds to the step's own task ({@code formId} on a
 *       USER_TASK, {@code ruleId} on a RULE).</li>
 *   <li>With sensitive variables: an input that reads one must be named by a sensitive pattern, so the
 *       value stays sealed in the task under its new name.</li>
 * </ul>
 */
public final class IoMappingRules {

    /** The step types that take a step-level {@code input}/{@code output}. */
    public static final Set<String> MAPPED_TYPES = Set.of("ACTION", "USER_TASK", "RULE", "PROCESS");

    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private IoMappingRules() {
    }

    /**
     * @param stepId          the step's id
     * @param type            the step's type name
     * @param input           the step's {@code input} as plain values, or null
     * @param output          the step's {@code output} as plain values, or null
     * @param outputVariables the step's {@code outputVariables}, or null
     */
    public static List<String> violations(String stepId, String type, Object input, Object output,
                                          Collection<String> outputVariables) {
        var violations = new ArrayList<String>();
        if (input == null && output == null) {
            return violations;
        }
        var where = "Step '" + stepId + "'";
        if (!MAPPED_TYPES.contains(type)) {
            var hint = switch (type == null ? "" : type) {
                case "HTTP_CALL" -> " (an HTTP_CALL maps with http.input / http.output)";
                case "LLM_CALL" -> " (an LLM_CALL maps its answer with llm.output)";
                case "AGENT" -> " (an AGENT maps with agent.input and agent.outputVariable)";
                default -> "";
            };
            violations.add(where + ": input and output apply to ACTION, USER_TASK, RULE and PROCESS steps" + hint);
            return violations;
        }
        if (input != null) {
            if (!(input instanceof Map<?, ?> map)) {
                violations.add(where + ": input is a map of variable name → template");
            } else {
                map.forEach((name, value) -> {
                    checkName(name, type, where + " input", violations);
                    if (value == null) {
                        violations.add(where + ": input." + name + " has no value (write \"\" for an empty text)");
                    }
                });
            }
        }
        if (output != null) {
            if (!(output instanceof Map<?, ?> map)) {
                violations.add(where + ": output is a map of variable name → expression");
            } else {
                if (map.isEmpty()) {
                    violations.add(where + ": output maps nothing; leave it out to keep what the step returns,"
                            + " or map at least one variable");
                }
                map.forEach((name, expression) -> {
                    checkName(name, type, where + " output", violations);
                    if (!(expression instanceof String text) || text.isBlank()) {
                        violations.add(where + ": output." + name + " must be an expression over what the step"
                                + " returned, e.g. \"id\" or \"result.total * 2\"");
                    } else if (TemplateSyntax.isTemplate(text)) {
                        violations.add(where + ": output." + name + " is an expression, not a template: write \""
                                + text.replace("${", "").replace("}", "").trim() + "\" without ${ }");
                    }
                });
            }
            if (outputVariables != null && !outputVariables.isEmpty()) {
                violations.add(where + ": output and outputVariables are two ways to say what reaches the"
                        + " process; declare one");
            }
        }
        return violations;
    }

    /** The bare expressions of an {@code output} block, by name (what each side then parses). */
    public static Map<String, String> outputExpressions(Object output) {
        var expressions = new java.util.LinkedHashMap<String, String>();
        if (output instanceof Map<?, ?> map) {
            map.forEach((name, expression) -> {
                if (expression instanceof String text && !text.isBlank()) {
                    expressions.put(String.valueOf(name), text);
                }
            });
        }
        return expressions;
    }

    /**
     * Input entries that read a sensitive variable under a name no sensitive pattern covers: the value would
     * travel to the worker, the child or the form in clear, under its new name.
     */
    public static List<String> sensitiveViolations(String stepId, Object input, Predicate<String> sensitive) {
        var violations = new ArrayList<String>();
        if (!(input instanceof Map<?, ?> map)) {
            return violations;
        }
        map.forEach((name, value) -> {
            var key = String.valueOf(name);
            if (sensitive.test(key)) {
                return;
            }
            var read = new LinkedHashSet<String>();
            collect(value, sensitive, read);
            if (!read.isEmpty()) {
                violations.add("Step '" + stepId + "': input." + key + " reads the sensitive variable(s) "
                        + String.join(", ", read) + "; map it to a name sensitiveVariables covers (e.g. "
                        + read.iterator().next() + " itself), so it stays sealed on its way to the step");
            }
        });
        return violations;
    }

    private static void collect(Object value, Predicate<String> sensitive, Set<String> found) {
        if (value instanceof String template) {
            found.addAll(SensitiveVariableRules.templateReferences(template, sensitive));
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(child -> collect(child, sensitive, found));
        } else if (value instanceof Collection<?> list) {
            list.forEach(child -> collect(child, sensitive, found));
        }
    }

    private static void checkName(Object name, String type, String where, List<String> violations) {
        var text = name == null ? "" : String.valueOf(name);
        if (!NAME.matcher(text).matches()) {
            violations.add(where + ": '" + text + "' is not a variable name (letters, digits and _, not starting"
                    + " with a digit)");
        } else if (text.startsWith("__")) {
            violations.add(where + ": '" + text + "' starts with __, which is reserved for the engine's own variables");
        } else if (TransformRules.RESERVED_NAMES.contains(text)) {
            violations.add(where + ": '" + text + "' is a name every template already reads ("
                    + String.join(", ", TransformRules.RESERVED_NAMES.stream().sorted().toList()) + ")");
        } else if (("USER_TASK".equals(type) && "formId".equals(text)) || ("RULE".equals(type) && "ruleId".equals(text))) {
            violations.add(where + ": '" + text + "' is added to the task by the engine itself");
        }
    }
}
