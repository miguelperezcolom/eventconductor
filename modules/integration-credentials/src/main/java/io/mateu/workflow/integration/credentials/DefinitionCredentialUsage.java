package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.Step;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;

/** Which definitions name a credential: any HTTP_CALL (inline PROCESS bodies included) with {@code auth: { credential }}. */
public final class DefinitionCredentialUsage implements Function<String, List<String>> {

    private final WorkflowDefinitionRepository definitions;

    public DefinitionCredentialUsage(WorkflowDefinitionRepository definitions) {
        this.definitions = definitions;
    }

    @Override
    public List<String> apply(String credential) {
        var using = new TreeSet<String>();
        for (var definition : definitions.findAll()) {
            if (names(definition.steps(), credential)) {
                using.add(definition.id());
            }
        }
        return List.copyOf(using);
    }

    private static boolean names(Collection<Step> steps, String credential) {
        if (steps == null) {
            return false;
        }
        for (var step : steps) {
            if (step.http() != null && step.http().auth() instanceof Map<?, ?> auth
                    && credential.equals(String.valueOf(auth.get("credential")))) {
                return true;
            }
            if (names(step.steps(), credential)) {
                return true;
            }
        }
        return false;
    }
}
