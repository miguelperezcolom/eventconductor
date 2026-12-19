package io.mateu.workflow.dtos;

import java.util.List;

/**
 * The variable names that belong to the engine, not to a process's data.
 *
 * <p>The engine tells a task things through variables of its own, added to the process's when the task
 * is dispatched: the form of a USER_TASK ({@code formId}) and who it is for ({@code __task}), the rule
 * of a RULE ({@code ruleId}), the rendered request of an HTTP_CALL, an LLM_CALL, an AGENT or a
 * PUBLISH_EVENT ({@code __http}, {@code __llm}, {@code __agent}, {@code __event}), and its own
 * bookkeeping ({@code __escalations}, {@code __timedOutByGroup}, {@code __group.<id>.startedAt}). Every
 * name starting with {@value #PREFIX} is reserved for it. Two rules keep data from standing in for one:
 *
 * <ul>
 *   <li>a process never takes a reserved name from what it is given — the variables it starts with, a
 *       worker's result, a message, an operator's correction ({@link #isReserved});</li>
 *   <li>whoever reads the engine's variable of a task reads the <em>last</em> one of that name
 *       ({@link #engineValue}): the engine adds its own after the process's, so even a task dispatched by
 *       an engine that did not drop a namesake first is read right.</li>
 * </ul>
 */
public final class ReservedVariables {

    /** The prefix of the engine's own variables. */
    public static final String PREFIX = "__";

    /** The task variable naming the form of a USER_TASK. */
    public static final String FORM_ID = "formId";

    /** The task variable naming the rule of a RULE. */
    public static final String RULE_ID = "ruleId";

    private ReservedVariables() {
    }

    /** Whether the name is one of the engine's own ({@code __task}, {@code __escalations} …), which data cannot write. */
    public static boolean isReserved(String name) {
        return name != null && name.startsWith(PREFIX);
    }

    /**
     * The value the engine gave a task for {@code name} — the last variable of that name, which is the
     * engine's — or null when the task has none.
     */
    public static String engineValue(List<Variable> variables, String name) {
        if (variables == null || name == null) {
            return null;
        }
        String value = null;
        for (var variable : variables) {
            if (variable != null && name.equals(variable.name())) {
                value = variable.value();
            }
        }
        return value;
    }
}
