package io.mateu.workflow.infra.in.trial;

import io.mateu.workflow.application.services.FactCoercer;
import io.mateu.workflow.application.services.RuleEvaluator;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.trial.TaskTrialOutcome;
import io.mateu.workflow.trial.TaskTrialRunner;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Trial runs ("try a step") of a RULE step's {@code evaluate-rule} task in this JVM: the rule named by the
 * {@code ruleId} variable evaluated against the other variables, coerced into facts the way the rules
 * worker coerces them — and the outputs answered, not replied.
 */
public final class RuleTaskTrialRunner implements TaskTrialRunner {

    /** The task a RULE step is dispatched as. */
    public static final String TASK_ID = "evaluate-rule";

    private final RuleEvaluator evaluator;
    private final FactCoercer coercer;

    public RuleTaskTrialRunner(RuleEvaluator evaluator, FactCoercer coercer) {
        this.evaluator = evaluator;
        this.coercer = coercer;
    }

    @Override
    public boolean serves(String taskId) {
        return TASK_ID.equals(taskId);
    }

    @Override
    public TaskTrialOutcome run(TaskExecutionRequested task) {
        var variables = task.variables() == null ? List.<Variable>of() : task.variables();
        // The engine's ruleId — the last of that name, never a process variable called the same.
        var ruleId = io.mateu.workflow.dtos.ReservedVariables.engineValue(variables,
                io.mateu.workflow.dtos.ReservedVariables.RULE_ID);
        if (ruleId == null || ruleId.isBlank()) {
            return TaskTrialOutcome.failed("Missing ruleId variable", List.of(), Map.of());
        }
        try {
            var facts = coercer.toFacts(variables);
            var result = evaluator.evaluate(ruleId, facts);
            var outputs = new ArrayList<Variable>();
            result.outputs().forEach((name, value) -> outputs.add(new Variable(name, value == null ? null : String.valueOf(value))));
            var observed = new LinkedHashMap<String, Object>();
            observed.put("facts", facts);
            observed.put("matched", result.matched());
            return TaskTrialOutcome.completed(outputs, Map.of("response", observed));
        } catch (RuntimeException e) {
            return TaskTrialOutcome.failed(e.getMessage() == null ? e.toString() : e.getMessage(), List.of(), Map.of());
        }
    }
}
