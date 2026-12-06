package io.mateu.workflow.trial;

import io.mateu.workflow.dtos.Variable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * How a trial run of a task ended ({@link TaskTrialRunner}).
 *
 * @param completed whether the handler completed (false: it failed, or no handler took it)
 * @param variables what it would have written to the process: its mapped outputs, or the variables it
 *                  reported with a failure
 * @param reason    why it failed, as the engine would have logged it; null when it completed
 * @param observed  what the handler reported it exchanged while it ran — the request it sent (credentials
 *                  redacted), the response it received — keyed by what it is ({@code request},
 *                  {@code response}); empty when the handler reports nothing
 */
public record TaskTrialOutcome(boolean completed, List<Variable> variables, String reason,
                               Map<String, Object> observed) {

    public TaskTrialOutcome {
        variables = variables == null ? List.of() : List.copyOf(variables);
        observed = observed == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(observed));
    }

    public static TaskTrialOutcome completed(List<Variable> variables, Map<String, Object> observed) {
        return new TaskTrialOutcome(true, variables, null, observed);
    }

    public static TaskTrialOutcome failed(String reason, List<Variable> variables, Map<String, Object> observed) {
        return new TaskTrialOutcome(false, variables, reason, observed);
    }
}
