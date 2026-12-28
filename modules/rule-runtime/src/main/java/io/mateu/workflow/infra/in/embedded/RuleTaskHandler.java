package io.mateu.workflow.infra.in.embedded;

import io.mateu.workflow.application.services.FactCoercer;
import io.mateu.workflow.application.services.RuleEvaluator;
import io.mateu.workflow.application.services.RuleFailures;
import io.mateu.workflow.application.services.RuleUnreadableException;
import io.mateu.workflow.application.services.SealedFactException;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A RULE step's {@code evaluate-rule} task as an ordinary {@link TaskHandler}: the rule named by the {@code ruleId}
 * variable, evaluated against the process variables (coerced into facts the way the Kafka rules worker coerces them),
 * its outputs answered as process variables. Registered with the worker SDK's registry, so in an embedded app it runs
 * on worker-embedded's dispatcher next to the application's own handlers.
 *
 * <p>A rule that cannot be evaluated (no {@code ruleId}, an unknown rule, an expression that fails) fails the step
 * without retries, as the Kafka rules worker does: evaluating it again gives the same answer.
 */
public final class RuleTaskHandler implements TaskHandler<Map<String, Object>, Map<String, Object>> {

    /** The task a RULE step is dispatched as. */
    public static final String TASK_ID = "evaluate-rule";

    /**
     * The runtime's own registration is version 0, so an application that registers {@code evaluate-rule} itself
     * (any version from 1) is the one a RULE step reaches — the registry serves a bare task id with its highest
     * version — and the two never clash on the same {@code <id>@<version>}.
     */
    public static final int VERSION = 0;

    private final RuleEvaluator evaluator;
    private final FactCoercer coercer;

    public RuleTaskHandler(RuleEvaluator evaluator, FactCoercer coercer) {
        this.evaluator = evaluator;
        this.coercer = coercer;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static TaskRegistration<Map<String, Object>, Map<String, Object>> registration(RuleEvaluator evaluator,
                                                                                          FactCoercer coercer) {
        Class<Map<String, Object>> map = (Class) Map.class;
        return new TaskRegistration<>(TASK_ID, VERSION, null, map, map, new RuleTaskHandler(evaluator, coercer));
    }

    @Override
    public Map<String, Object> handle(Map<String, Object> input, TaskContext context) {
        var variables = new ArrayList<Variable>();
        if (input != null) {
            input.forEach((name, value) -> variables.add(new Variable(name, value == null ? null : String.valueOf(value))));
        }
        var ruleId = input == null ? null : input.get("ruleId");
        if (ruleId == null || String.valueOf(ruleId).isBlank()) {
            throw new TaskFailure("RULE_ID_MISSING", "Missing ruleId variable", false);
        }
        var id = String.valueOf(ruleId);
        try {
            var result = evaluator.evaluate(id, coercer.toFacts(variables));
            var outputs = new LinkedHashMap<String, Object>();
            result.outputs().forEach((name, value) -> outputs.put(name, FactCoercer.asVariableValue(value)));
            // What the rule gave a value to; the values are in the process.
            context.log("Rule " + id + (result.matched() ? " matched: " + String.join(", ", result.outputs().keySet()) : " did not match"));
            return outputs;
        } catch (TaskFailure failure) {
            throw failure;
        } catch (SealedFactException e) {
            // Unlike the rule's own failures, another worker, or this one once it has the key, can do it.
            throw new TaskFailure("RULE_VARIABLE_SEALED", "Rule " + id + " could not be evaluated: " + e.getMessage(), true);
        } catch (RuleUnreadableException e) {
            throw new TaskFailure("RULE_UNREADABLE", "Rule " + id + " could not be evaluated: " + e.getMessage(), e.retryable());
        } catch (RuntimeException e) {
            throw new TaskFailure("RULE_EVALUATION_FAILED",
                    "Rule " + id + " could not be evaluated: " + RuleFailures.describe(e), false);
        }
    }
}
